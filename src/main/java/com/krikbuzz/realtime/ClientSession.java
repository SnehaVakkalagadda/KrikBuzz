package com.krikbuzz.realtime;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-client send queue and replay state machine.
 *
 * Locking order (strictly one direction to prevent deadlock):
 *   replayLock -> sendLock
 *
 * Guarantees:
 * - Replay streams directly under sendLock with TCP backpressure and does NOT
 *   count against maxQueue (so replaying 2,000+ balls never trips slow_consumer).
 * - While replaying, live balls are buffered up to maxQueue; if more live balls
 *   arrive during a very long replay, the buffer is cleared and dirtyDuringReplay
 *   makes the replay thread catch up from PostgreSQL instead of dropping or closing.
 * - In LIVE mode, seq check and enqueue happen inside the same replayLock.
 * - On live overflow, closed is set true immediately, queues are cleared, and no
 *   further ball is ever enqueued or sent after a gap.
 */
class ClientSession {
    private record BufferedBall(long seq, String json) {}

    private final WebSocketSession socket;
    private final String matchId;
    private final int maxQueue;
    private final ExecutorService executor;

    // Guards buffering, liveBuffer, dirtyDuringReplay, sendQueue, queueSize, lastEnqueuedSeq, closed.
    private final Object replayLock = new Object();
    // Serializes actual socket.sendMessage() calls between replay thread and ws-sender pool.
    private final Object sendLock = new Object();

    private final ConcurrentLinkedQueue<WebSocketMessage<?>> sendQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private int queueSize = 0;

    private boolean buffering;
    private boolean dirtyDuringReplay = false;
    private final List<BufferedBall> liveBuffer = new ArrayList<>();
    private long lastEnqueuedSeq = 0;
    private volatile boolean closed = false;

    ClientSession(
            WebSocketSession socket,
            String matchId,
            int maxQueue,
            ExecutorService executor,
            boolean startBuffering
    ) {
        this.socket = socket;
        this.matchId = matchId;
        this.maxQueue = maxQueue;
        this.executor = executor;
        this.buffering = startBuffering;
    }

    WebSocketSession socket() {
        return socket;
    }

    String matchId() {
        return matchId;
    }

    boolean isClosed() {
        return closed || !socket.isOpen();
    }

    /**
     * Sends one historical replay ball directly under sendLock (TCP backpressure,
     * zero queue growth against maxQueue). Returns false if the session closed.
     */
    boolean sendReplayBall(long seq, String json) {
        if (isClosed()) {
            return false;
        }
        synchronized (sendLock) {
            if (isClosed()) {
                return false;
            }
            try {
                socket.sendMessage(new TextMessage(json));
            } catch (IOException | IllegalStateException ex) {
                markClosedAndCloseAsync(CloseStatus.SERVER_ERROR);
                return false;
            }
        }
        synchronized (replayLock) {
            if (seq > lastEnqueuedSeq) {
                lastEnqueuedSeq = seq;
            }
        }
        return true;
    }

    void onLiveBall(long seq, String json) {
        boolean shouldSchedule = false;
        synchronized (replayLock) {
            if (closed || !socket.isOpen()) {
                return;
            }
            if (buffering) {
                if (dirtyDuringReplay) {
                    // Replay thread will re-read from DB anyway; skip queueing.
                    return;
                }
                if (liveBuffer.size() >= maxQueue) {
                    // Long replay: keep memory O(1) and ask the replay thread to fetch from DB.
                    liveBuffer.clear();
                    dirtyDuringReplay = true;
                    return;
                }
                liveBuffer.add(new BufferedBall(seq, json));
                return;
            }
            if (seq <= lastEnqueuedSeq) {
                return;
            }
            if (queueSize >= maxQueue) {
                markClosedLocked(CloseStatus.POLICY_VIOLATION.withReason("slow_consumer"));
                return;
            }
            lastEnqueuedSeq = seq;
            sendQueue.add(new TextMessage(json));
            queueSize++;
            shouldSchedule = true;
        }
        if (shouldSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Attempts to switch from REPLAYING to LIVE once the DB catch-up reaches the end.
     * Returns false if live balls overflowed the buffer during replay and another DB
     * catch-up pass is required.
     */
    boolean tryFinishReplay(long replayedThroughSeq) {
        List<BufferedBall> toSend;
        synchronized (replayLock) {
            if (closed || !socket.isOpen()) {
                return true;
            }
            if (dirtyDuringReplay) {
                dirtyDuringReplay = false;
                liveBuffer.clear();
                return false;
            }
            if (liveBuffer.isEmpty()) {
                lastEnqueuedSeq = Math.max(lastEnqueuedSeq, replayedThroughSeq);
                buffering = false;
                return true;
            }
            toSend = new ArrayList<>(liveBuffer);
            liveBuffer.clear();
            toSend.sort(Comparator.comparingLong(BufferedBall::seq));

            long cursor = replayedThroughSeq;
            for (BufferedBall pending : toSend) {
                if (pending.seq() > cursor) {
                    cursor = pending.seq();
                }
            }
            // Send buffered live balls under sendLock while keeping replayLock so no live ball overtakes them.
            synchronized (sendLock) {
                long sentCursor = replayedThroughSeq;
                for (BufferedBall pending : toSend) {
                    if (pending.seq() <= sentCursor) {
                        continue;
                    }
                    try {
                        if (!socket.isOpen()) {
                            markClosedLocked(CloseStatus.NORMAL);
                            return true;
                        }
                        socket.sendMessage(new TextMessage(pending.json()));
                        sentCursor = pending.seq();
                    } catch (IOException | IllegalStateException ex) {
                        markClosedLocked(CloseStatus.SERVER_ERROR);
                        return true;
                    }
                }
                lastEnqueuedSeq = Math.max(lastEnqueuedSeq, sentCursor);
            }
            buffering = false;
            return true;
        }
    }

    void enqueueText(String json) {
        enqueueFrame(new TextMessage(json));
    }

    void enqueueFrame(WebSocketMessage<?> frame) {
        boolean shouldSchedule = false;
        synchronized (replayLock) {
            if (closed || !socket.isOpen() || buffering) {
                // Transient non-ball frames (presence, ping) are skipped while replaying to avoid blocking replay.
                return;
            }
            if (queueSize >= maxQueue) {
                markClosedLocked(CloseStatus.POLICY_VIOLATION.withReason("slow_consumer"));
                return;
            }
            sendQueue.add(frame);
            queueSize++;
            shouldSchedule = true;
        }
        if (shouldSchedule) {
            scheduleDrain();
        }
    }

    void markClosedAndCloseAsync(CloseStatus status) {
        synchronized (replayLock) {
            markClosedLocked(status);
        }
    }

    private void markClosedLocked(CloseStatus status) {
        if (closed) {
            return;
        }
        closed = true;
        sendQueue.clear();
        liveBuffer.clear();
        queueSize = 0;
        executor.execute(() -> closeQuietly(status));
    }

    private void scheduleDrain() {
        if (draining.compareAndSet(false, true)) {
            executor.execute(this::drain);
        }
    }

    private void drain() {
        try {
            while (!closed && socket.isOpen()) {
                WebSocketMessage<?> msg;
                synchronized (replayLock) {
                    if (closed || buffering) {
                        break;
                    }
                    msg = sendQueue.poll();
                    if (msg == null) {
                        break;
                    }
                    queueSize--;
                }
                synchronized (sendLock) {
                    if (closed || !socket.isOpen()) {
                        break;
                    }
                    socket.sendMessage(msg);
                }
            }
        } catch (IOException | IllegalStateException ex) {
            markClosedAndCloseAsync(CloseStatus.SERVER_ERROR);
        } finally {
            draining.set(false);
            boolean more;
            synchronized (replayLock) {
                more = !closed && !buffering && socket.isOpen() && !sendQueue.isEmpty();
            }
            if (more) {
                scheduleDrain();
            }
        }
    }

    private void closeQuietly(CloseStatus status) {
        try {
            if (socket.isOpen()) {
                socket.close(status);
            }
        } catch (IOException ignored) {
        }
    }
}
