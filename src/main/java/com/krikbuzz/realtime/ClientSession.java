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
 *   replayLock -> sendLock  (AND socket I/O NEVER happens while holding replayLock!)
 *
 * Guarantees:
 * - Replay streams directly under sendLock with TCP backpressure and does NOT
 *   count against maxQueue (so replaying 2,000+ balls never trips slow_consumer).
 * - tryFinishReplay() copies liveBuffer and releases replayLock BEFORE any
 *   socket.sendMessage(), so one slow reconnecting client can NEVER block
 *   onLiveBall() for the shared broadcast thread.
 * - While replaying, if more than maxQueue live balls arrive, the buffer is
 *   cleared and dirtyDuringReplay makes the replay thread catch up from Postgres.
 * - In LIVE mode, seq check and enqueue happen inside the same replayLock.
 * - On live overflow, closed is set true immediately, queues are cleared, and no
 *   further ball is ever enqueued or sent after a gap.
 */
class ClientSession {
    private record BufferedBall(long seq, String json) {}

    enum ReplayStepStatus { DONE, DRAINED_CONTINUE, NEEDS_DB_CATCHUP }
    record ReplayStepResult(ReplayStepStatus status, long cursor) {}

    private final WebSocketSession socket;
    private final String matchId;
    private final int maxQueue;
    private final ExecutorService executor;

    // Guards buffering, liveBuffer, dirtyDuringReplay, sendQueue, queueSize, lastEnqueuedSeq, closed.
    // Never perform socket I/O while holding this lock!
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
                    return;
                }
                if (liveBuffer.size() >= maxQueue) {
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
     * Advances replay toward LIVE without EVER performing socket I/O while holding replayLock.
     * Callers loop on DRAINED_CONTINUE and re-page Postgres on NEEDS_DB_CATCHUP.
     */
    ReplayStepResult tryFinishReplay(long replayedThroughSeq) {
        List<BufferedBall> toSend;
        synchronized (replayLock) {
            if (closed || !socket.isOpen()) {
                return new ReplayStepResult(ReplayStepStatus.DONE, replayedThroughSeq);
            }
            if (dirtyDuringReplay) {
                dirtyDuringReplay = false;
                liveBuffer.clear();
                return new ReplayStepResult(ReplayStepStatus.NEEDS_DB_CATCHUP, replayedThroughSeq);
            }
            if (liveBuffer.isEmpty()) {
                lastEnqueuedSeq = Math.max(lastEnqueuedSeq, replayedThroughSeq);
                buffering = false;
                return new ReplayStepResult(ReplayStepStatus.DONE, replayedThroughSeq);
            }
            toSend = new ArrayList<>(liveBuffer);
            liveBuffer.clear();
        }

        // Socket I/O happens strictly OUTSIDE replayLock so onLiveBall() never blocks on a slow client.
        toSend.sort(Comparator.comparingLong(BufferedBall::seq));
        long sentCursor = replayedThroughSeq;
        synchronized (sendLock) {
            for (BufferedBall pending : toSend) {
                if (pending.seq() <= sentCursor) {
                    continue;
                }
                if (isClosed()) {
                    return new ReplayStepResult(ReplayStepStatus.DONE, sentCursor);
                }
                try {
                    socket.sendMessage(new TextMessage(pending.json()));
                    sentCursor = pending.seq();
                } catch (IOException | IllegalStateException ex) {
                    markClosedAndCloseAsync(CloseStatus.SERVER_ERROR);
                    return new ReplayStepResult(ReplayStepStatus.DONE, sentCursor);
                }
            }
        }
        synchronized (replayLock) {
            if (sentCursor > lastEnqueuedSeq) {
                lastEnqueuedSeq = sentCursor;
            }
        }
        return new ReplayStepResult(ReplayStepStatus.DRAINED_CONTINUE, sentCursor);
    }

    void enqueueText(String json) {
        enqueueFrame(new TextMessage(json));
    }

    void enqueueFrame(WebSocketMessage<?> frame) {
        boolean shouldSchedule = false;
        synchronized (replayLock) {
            if (closed || !socket.isOpen() || buffering) {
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
