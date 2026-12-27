package com.krikbuzz.realtime;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ClientSessionOverflowTest {

    @Test
    void overflowMarksClientClosedImmediatelyAndNeverSendsLaterBalls() throws Exception {
        WebSocketSession socket = mock(WebSocketSession.class);
        AtomicBoolean open = new AtomicBoolean(true);
        CountDownLatch blockFirstSend = new CountDownLatch(1);
        CountDownLatch firstSendStarted = new CountDownLatch(1);
        List<String> sent = new CopyOnWriteArrayList<>();

        when(socket.isOpen()).thenAnswer(inv -> open.get());
        doAnswer(inv -> {
            open.set(false);
            return null;
        }).when(socket).close(any(CloseStatus.class));
        doAnswer(inv -> {
            WebSocketMessage<?> msg = inv.getArgument(0);
            if (msg instanceof TextMessage tm) {
                firstSendStarted.countDown();
                blockFirstSend.await(2, TimeUnit.SECONDS);
                sent.add(tm.getPayload());
            }
            return null;
        }).when(socket).sendMessage(any());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // maxQueue = 2 in LIVE mode
            ClientSession session = new ClientSession(socket, "demo", 2, pool, false);
            session.onLiveBall(1, "{\"seq\":1}");
            assertTrue(firstSendStarted.await(2, TimeUnit.SECONDS));

            // Queue 2 more balls (fills queue to maxQueue = 2), then 4th overflows!
            session.onLiveBall(2, "{\"seq\":2}");
            session.onLiveBall(3, "{\"seq\":3}");
            session.onLiveBall(4, "{\"seq\":4}"); // Triggers immediate close!

            assertTrue(session.isClosed(), "Session must be marked closed immediately on overflow");

            // Unblock sender and try sending ball 5 — must NEVER be enqueued or delivered after gap!
            blockFirstSend.countDown();
            session.onLiveBall(5, "{\"seq\":5}");
            Thread.sleep(150);

            assertFalse(sent.contains("{\"seq\":4}"), "Overflowing ball must not be delivered");
            assertFalse(sent.contains("{\"seq\":5}"), "Later ball after gap must never be delivered");
            verify(socket, atLeastOnce()).close(argThat(s -> s.getCode() == CloseStatus.POLICY_VIOLATION.getCode()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void tryFinishReplayNeverBlocksOnLiveBallDuringSlowSocketIo() throws Exception {
        WebSocketSession socket = mock(WebSocketSession.class);
        AtomicBoolean open = new AtomicBoolean(true);
        CountDownLatch sendStarted = new CountDownLatch(1);
        CountDownLatch releaseSend = new CountDownLatch(1);
        List<String> sent = new CopyOnWriteArrayList<>();

        when(socket.isOpen()).thenAnswer(inv -> open.get());
        doAnswer(inv -> {
            WebSocketMessage<?> msg = inv.getArgument(0);
            if (msg instanceof TextMessage tm) {
                if (tm.getPayload().contains("\"seq\":2")) {
                    sendStarted.countDown();
                    releaseSend.await(3, TimeUnit.SECONDS);
                }
                sent.add(tm.getPayload());
            }
            return null;
        }).when(socket).sendMessage(any());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ClientSession session = new ClientSession(socket, "demo", 10, pool, true);
            // Queue ball 2 into liveBuffer while replaying.
            session.onLiveBall(2, "{\"seq\":2}");

            // Run tryFinishReplay on a separate thread; it will block in socket.sendMessage(ball 2).
            var finishFuture = pool.submit(() -> session.tryFinishReplay(1));
            assertTrue(sendStarted.await(2, TimeUnit.SECONDS));

            // onLiveBall(3) MUST return immediately (< 200ms) even while tryFinishReplay is blocked in I/O!
            long t0 = System.nanoTime();
            session.onLiveBall(3, "{\"seq\":3}");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 200, "onLiveBall blocked on slow reconnecting client I/O: " + elapsedMs + "ms");

            // Unblock sendMessage; first pass returns DRAINED_CONTINUE, second pass sends ball 3, third switches LIVE.
            releaseSend.countDown();
            var r1 = finishFuture.get(2, TimeUnit.SECONDS);
            assertEquals(ClientSession.ReplayStepStatus.DRAINED_CONTINUE, r1.status());
            var r2 = session.tryFinishReplay(r1.cursor());
            assertEquals(ClientSession.ReplayStepStatus.DRAINED_CONTINUE, r2.status());
            var r3 = session.tryFinishReplay(r2.cursor());
            assertEquals(ClientSession.ReplayStepStatus.DONE, r3.status());

            assertEquals(List.of("{\"seq\":2}", "{\"seq\":3}"), sent);
        } finally {
            releaseSend.countDown();
            pool.shutdownNow();
        }
    }
}
