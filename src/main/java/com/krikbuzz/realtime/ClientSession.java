package com.krikbuzz.realtime;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-client send queue and replay buffer. Guarantees:
 * - Only one thread sends on a WebSocketSession at a time.
 * - During replay, live balls are buffered and deduplicated by seq before switching live.
 * - A slow client exceeding maxQueue is closed instead of stalling other viewers.
 */
class ClientSession {
    private record BufferedBall(long seq, String json) {}

    private final WebSocketSession socket;
    private final String matchId;
    private final int maxQueue;
    private final ExecutorService executor;

    private final ConcurrentLinkedQueue<WebSocketMessage<?>> sendQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queueSize = new AtomicInteger(0);
    private final AtomicBoolean draining = new AtomicBoolean(false);

    private final Object replayLock = new Object();
    private boolean buffering;
    private final ConcurrentLinkedQueue<BufferedBall> liveBuffer = new ConcurrentLinkedQueue<>();
    private long lastEnqueuedSeq = 0;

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

    void onLiveBall(long seq, String json) {
        synchronized (replayLock) {
            if (buffering) {
                liveBuffer.add(new BufferedBall(seq, json));
                if (liveBuffer.size() > maxQueue) {
                    closeAsync(CloseStatus.POLICY_VIOLATION.withReason("buffer_overflow"));
                }
                return;
            }
            if (seq <= lastEnqueuedSeq) {
                return;
            }
            lastEnqueuedSeq = seq;
        }
        enqueueText(json);
    }

    void flushBufferAndGoLive(long replayedThroughSeq) {
        synchronized (replayLock) {
            long cursor = replayedThroughSeq;
            BufferedBall pending;
            while ((pending = liveBuffer.poll()) != null) {
                if (pending.seq() > cursor) {
                    enqueueText(pending.json());
                    cursor = pending.seq();
                }
            }
            lastEnqueuedSeq = Math.max(lastEnqueuedSeq, cursor);
            buffering = false;
        }
    }

    void enqueueText(String json) {
        enqueueFrame(new TextMessage(json));
    }

    void enqueueFrame(WebSocketMessage<?> frame) {
        if (!socket.isOpen()) {
            return;
        }
        int newSize = queueSize.incrementAndGet();
        if (newSize > maxQueue) {
            queueSize.decrementAndGet();
            closeAsync(CloseStatus.POLICY_VIOLATION.withReason("slow_consumer"));
            return;
        }
        sendQueue.add(frame);
        scheduleDrain();
    }

    private void scheduleDrain() {
        if (draining.compareAndSet(false, true)) {
            executor.execute(this::drain);
        }
    }

    private void drain() {
        try {
            while (socket.isOpen()) {
                WebSocketMessage<?> msg = sendQueue.poll();
                if (msg == null) {
                    break;
                }
                queueSize.decrementAndGet();
                socket.sendMessage(msg);
            }
        } catch (IOException | IllegalStateException ex) {
            closeQuietly(CloseStatus.SERVER_ERROR);
        } finally {
            draining.set(false);
            if (socket.isOpen() && !sendQueue.isEmpty()) {
                scheduleDrain();
            }
        }
    }

    private void closeAsync(CloseStatus status) {
        executor.execute(() -> closeQuietly(status));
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
