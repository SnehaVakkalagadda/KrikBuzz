package com.krikbuzz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.config.AppProperties;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketRules;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.match.MatchSimulatorScheduler;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Phase2RealtimeBugsTest {

    @LocalServerPort
    private int port;

    @Autowired
    private MatchService matchService;

    @Autowired
    private MatchRepository matchRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    private WebSocket openBallClient(long since, List<Long> received, CompletableFuture<Void> done, long targetCount, AtomicBoolean closedEarly) throws Exception {
        String query = since >= 0 ? "?matchId=demo&since=" + since : "?matchId=demo";
        URI uri = URI.create("ws://localhost:" + port + "/ws" + query);
        WebSocket.Listener listener = new WebSocket.Listener() {
            private final StringBuilder buf = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    String text = buf.toString();
                    buf.setLength(0);
                    try {
                        JsonNode node = objectMapper.readTree(text);
                        if ("ball".equals(node.path("type").asText())) {
                            received.add(node.get("seq").asLong());
                            if (received.size() >= targetCount) {
                                done.complete(null);
                            }
                        }
                    } catch (Exception e) {
                        done.completeExceptionally(e);
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                if (!done.isDone()) {
                    closedEarly.set(true);
                    done.completeExceptionally(new AssertionError("WebSocket closed early: " + statusCode + " " + reason + " after " + received.size() + " balls"));
                }
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                if (!done.isDone()) {
                    done.completeExceptionally(error);
                }
            }
        };
        return HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(uri, listener).get(5, TimeUnit.SECONDS);
    }

    @Test
    void replayHandles2000BallsWhileLiveBallsBowlWithoutClosingOrGaps() throws Exception {
        // Reset demo balls and seed 2000 historical balls cleanly in one batch.
        long baseSeq = matchService.getMatch("demo").seq();
        int historyCount = 2000;
        long seedEnd = baseSeq + historyCount;
        jdbc.update("UPDATE matches SET seq = ? WHERE id = 'demo'", seedEnd);

        Instant now = Instant.now();
        List<Object[]> batch = new ArrayList<>(historyCount);
        for (int i = 1; i <= historyCount; i++) {
            long seq = baseSeq + i;
            int legalBalls = (i - 1) % 120;
            int overNo = CricketRules.currentOverNumber(legalBalls);
            int ballInOver = (legalBalls % 6) + 1;
            batch.add(new Object[]{
                    "demo", seq, 1, 1, overNo, ballInOver, true,
                    "Aarav Nair", "Devansh Pillai", 0, 0, null, false, null,
                    0, 0, CricketRules.formatOvers(legalBalls + 1), 0.0, null,
                    "Seeded ball " + seq, "template", Timestamp.from(now.minusSeconds(historyCount - i))
            });
        }
        jdbc.batchUpdate("""
                INSERT INTO balls (
                    match_id, seq, game_no, innings, over_no, ball_in_over, is_legal,
                    batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                    score_runs, score_wickets, score_overs, score_run_rate, score_target,
                    commentary, commentary_source, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, batch);

        int liveCount = 15;
        long totalExpected = historyCount + liveCount;
        List<Long> received = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        AtomicBoolean closedEarly = new AtomicBoolean(false);

        WebSocket ws = openBallClient(baseSeq, received, done, totalExpected, closedEarly);

        // Bowl 15 live balls concurrently during replay!
        CompletableFuture<Void> liveBowling = CompletableFuture.runAsync(() -> {
            for (int i = 0; i < liveCount; i++) {
                matchService.bowlOneBall("demo");
            }
        });

        liveBowling.get(10, TimeUnit.SECONDS);
        done.get(15, TimeUnit.SECONDS);
        assertFalse(closedEarly.get(), "Connection closed before replay finished");
        assertFalse(ws.isOutputClosed(), "WebSocket should still be open");

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);

        assertEquals(totalExpected, received.size(), "Expected all replayed + live balls");
        Set<Long> unique = new HashSet<>(received);
        assertEquals(totalExpected, unique.size(), "Duplicate balls detected");
        for (int i = 0; i < totalExpected; i++) {
            assertEquals(baseSeq + 1 + i, received.get(i), "Gap or out-of-order seq at index " + i);
        }
    }

    @Test
    void concurrentSimulateCallsBroadcastEverySeqInStrictOrder() throws Exception {
        long startSeq = matchService.getMatch("demo").seq();
        int clientCount = 5;
        int ballCount = 24;

        List<List<Long>> allReceived = new ArrayList<>();
        List<CompletableFuture<Void>> dones = new ArrayList<>();
        List<WebSocket> sockets = new ArrayList<>();
        for (int i = 0; i < clientCount; i++) {
            List<Long> rec = new CopyOnWriteArrayList<>();
            CompletableFuture<Void> done = new CompletableFuture<>();
            allReceived.add(rec);
            dones.add(done);
            sockets.add(openBallClient(startSeq, rec, done, ballCount, new AtomicBoolean(false)));
        }

        // Fire all simulate calls at the exact same instant using a start latch.
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch ready = new CountDownLatch(ballCount);
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<BallMessage>> calls = new ArrayList<>();
        for (int i = 0; i < ballCount; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return matchService.bowlOneBall("demo");
            }, pool));
        }
        ready.await(5, TimeUnit.SECONDS);
        go.countDown();
        for (var f : calls) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        for (int i = 0; i < clientCount; i++) {
            dones.get(i).get(10, TimeUnit.SECONDS);
            sockets.get(i).sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
            List<Long> rec = allReceived.get(i);
            assertEquals(ballCount, rec.size(), "Client " + i + " missed balls: " + rec);
            for (int j = 0; j < ballCount; j++) {
                assertEquals(startSeq + 1 + j, rec.get(j),
                        "Client " + i + " got out-of-order seq at index " + j + ": " + rec);
            }
        }
    }

    @Test
    void leaseHandoverBroadcastsBallsSavedByPreviousInstanceBeforeNewBall() throws Exception {
        long startSeq = matchService.getMatch("demo").seq();

        // Instance B scheduler has already seen startSeq, and does NOT hold the lease yet.
        AppProperties props = new AppProperties(
                "test", null, null, null, null,
                new AppProperties.Simulator(true, 2500, 10, 48),
                null
        );
        MatchSimulatorScheduler instanceB = new MatchSimulatorScheduler(props, matchRepository, matchService);
        instanceB.setLastSeenSeqForTest(startSeq);

        // Make sure another instance currently holds the lease.
        assertTrue(matchRepository.tryAcquireLease("demo-simulator", "instance-A", 30));

        // Connect a live client to Instance B (this server's WebSocket hub).
        List<Long> received = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        WebSocket ws = openBallClient(startSeq, received, done, 4, new AtomicBoolean(false));

        // Simulate Instance A saving 3 balls directly to DB WITHOUT calling Instance B's listeners.
        Instant now = Instant.now();
        for (int i = 1; i <= 3; i++) {
            long seq = startSeq + i;
            BallMessage b = new BallMessage(
                    "ball", seq, "demo", 1, 1, 1, i,
                    "Aarav Nair", "Devansh Pillai", 1, 0, null, false, null,
                    new BallMessage.Score(i, 0, "0." + i, 6.0, null),
                    "Instance A ball " + seq, "template", now.toString()
            );
            matchRepository.insertBall(b, true);
            jdbc.update("UPDATE matches SET seq = ? WHERE id = 'demo'", seq);
        }

        // Expire Instance A's lease so Instance B takes it over on the next tick!
        jdbc.update("UPDATE simulator_lease SET expires_at = NOW() - INTERVAL '5 seconds' WHERE lease_name = 'demo-simulator'");

        instanceB.tick(); // Must broadcast startSeq+1..startSeq+3 FIRST, then bowl startSeq+4!

        done.get(5, TimeUnit.SECONDS);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);

        assertEquals(4, received.size(), "Client on Instance B missed balls: " + received);
        for (int i = 0; i < 4; i++) {
            assertEquals(startSeq + 1 + i, received.get(i),
                    "Expected strict order on lease handover: " + received);
        }
    }
}
