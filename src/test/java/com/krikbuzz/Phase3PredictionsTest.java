package com.krikbuzz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallOutcome;
import com.krikbuzz.match.CricketSimulatorEngine;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.prediction.PredictionRules;
import com.krikbuzz.prediction.PredictionService;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Phase3PredictionsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MatchService matchService;

    @Autowired
    private MatchRepository matchRepository;

    @Autowired
    private PredictionService predictionService;

    private String signupFan(String prefix) throws Exception {
        String email = prefix + "-" + System.nanoTime() + "@example.com";
        String res = mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Password123!","name":"%s"}
                                """.formatted(email, prefix)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(res).get("token").asText();
    }

    @Test
    void unknownApiRouteReturns404AndWrongMethodReturns405() throws Exception {
        String token = signupFan("notfoundcheck");
        mockMvc.perform(get("/api/matches/demo/does-not-exist-xyz")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"))
                .andExpect(jsonPath("$.message").exists());

        mockMvc.perform(delete("/api/health"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error").value("method_not_allowed"))
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    void predictionBucketsAndScoringRulesAreExact() {
        assertEquals("0-5", PredictionRules.bucketForRuns(0));
        assertEquals("0-5", PredictionRules.bucketForRuns(5));
        assertEquals("6-10", PredictionRules.bucketForRuns(6));
        assertEquals("6-10", PredictionRules.bucketForRuns(10));
        assertEquals("11+", PredictionRules.bucketForRuns(11));

        assertEquals(10, PredictionRules.scorePoints("0-5", "0-5"));
        assertEquals(10, PredictionRules.scorePoints("6-10", "6-10"));
        assertEquals(10, PredictionRules.scorePoints("11+", "11+"));
        assertEquals(3, PredictionRules.scorePoints("0-5", "6-10"));
        assertEquals(3, PredictionRules.scorePoints("6-10", "11+"));
        assertEquals(0, PredictionRules.scorePoints("0-5", "11+"));
        assertEquals(0, PredictionRules.scorePoints("11+", "0-5"));
    }

    @Test
    void predictionsRequireAuthValidateInputRejectDuplicatesAndRespectOverLock() throws Exception {
        // Requires login
        mockMvc.perform(post("/api/matches/demo/predictions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"innings":1,"over":10,"bucket":"6-10"}
                                """))
                .andExpect(status().isUnauthorized());

        String token = signupFan("predictor");

        // Invalid bucket -> 400
        mockMvc.perform(post("/api/matches/demo/predictions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"innings":1,"over":10,"bucket":"12-20"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_input"));

        // Determine an unstarted future over in the current innings
        var snap = matchService.getMatch("demo");
        int nextOver = Math.min(20, (Integer.parseInt(snap.score().overs().split("\\.")[0])) + 2);
        int currInnings = snap.innings();

        // Create prediction
        mockMvc.perform(post("/api/matches/demo/predictions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"innings":%d,"over":%d,"bucket":"6-10"}
                                """.formatted(currInnings, nextOver)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.bucket").value("6-10"));

        // Duplicate -> 409
        mockMvc.perform(post("/api/matches/demo/predictions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"innings":%d,"over":%d,"bucket":"0-5"}
                                """.formatted(currInnings, nextOver)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("duplicate_prediction"));

        // Bowl at least one ball so current over is locked -> 409
        matchService.bowlOneBall("demo");
        var afterBall = matchService.getMatch("demo");
        int lockedOver = Integer.parseInt(afterBall.score().overs().split("\\.")[0]) + 1;
        if (afterBall.currentOverBalls().isEmpty()) {
            // Just ended an over; bowl one more ball to start the new over
            matchService.bowlOneBall("demo");
            afterBall = matchService.getMatch("demo");
            lockedOver = Integer.parseInt(afterBall.score().overs().split("\\.")[0]) + 1;
        }
        mockMvc.perform(post("/api/matches/demo/predictions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"innings":%d,"over":%d,"bucket":"0-5"}
                                """.formatted(afterBall.innings(), lockedOver)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("over_locked"));

        // Leaderboard is public
        mockMvc.perform(get("/api/matches/demo/leaderboard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leaderboard").isArray());
    }

    @Test
    void twentySimultaneousIdenticalPredictionsStoreExactlyOne() throws Exception {
        String token = signupFan("racefan");
        var snap = matchService.getMatch("demo");
        int targetInnings = snap.innings() == 1 ? 2 : 1; // guaranteed unstarted (next innings / next game)

        int attempts = 20;
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch ready = new CountDownLatch(attempts);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Integer> otherStatuses = new CopyOnWriteArrayList<>();

        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            futures.add(CompletableFuture.runAsync(() -> {
                ready.countDown();
                try {
                    go.await();
                    int status = mockMvc.perform(post("/api/matches/demo/predictions")
                                    .header("Authorization", "Bearer " + token)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {"innings":%d,"over":1,"bucket":"11+"}
                                            """.formatted(targetInnings)))
                            .andReturn().getResponse().getStatus();
                    if (status == 201) created.incrementAndGet();
                    else if (status == 409) conflicts.incrementAndGet();
                    else otherStatuses.add(status);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, pool));
        }

        ready.await(5, TimeUnit.SECONDS);
        go.countDown();
        for (var f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(1, created.get(), "Exactly one prediction must succeed");
        assertEquals(19, conflicts.get(), "Remaining 19 must return 409");
        assertTrue(otherStatuses.isEmpty(), "Unexpected statuses: " + otherStatuses);
    }

    @Test
    void scoringAndVoidingOnEarlyInningsEndWorkCorrectly() {
        var row = matchRepository.findById("demo").orElseThrow();
        int g = row.gameNo();
        int inn = row.innings();
        // Use a dedicated fresh user via signup helper? Simpler: check via repository using seeded admin?
        // Actually reuse signup via MockMvc!
        try {
            String token = signupFan("scorer");
            // Predict future over 19 and over 20 in current innings (if not started)
            if (inn == 1) {
                mockMvc.perform(post("/api/matches/demo/predictions")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"innings":1,"over":19,"bucket":"6-10"}
                                        """))
                        .andExpect(status().isCreated());
                mockMvc.perform(post("/api/matches/demo/predictions")
                                .header("Authorization", "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"innings":1,"over":20,"bucket":"0-5"}
                                        """))
                        .andExpect(status().isCreated());

                // Simulate over 19 ending with 8 runs (exact match -> 10 pts) and innings ending early
                predictionService.onOverCompleted("demo", g, 1, 19, 8, true);

                String hist = mockMvc.perform(get("/api/matches/demo/predictions/me")
                                .header("Authorization", "Bearer " + token))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
                JsonNode arr = objectMapper.readTree(hist);
                boolean foundScored = false;
                boolean foundVoid = false;
                for (JsonNode n : arr) {
                    if (n.get("over").asInt() == 19) {
                        assertEquals("scored", n.get("status").asText());
                        assertEquals(10, n.get("points").asInt());
                        assertEquals("6-10", n.get("actualBucket").asText());
                        foundScored = true;
                    }
                    if (n.get("over").asInt() == 20) {
                        assertEquals("void", n.get("status").asText());
                        assertEquals(0, n.get("points").asInt());
                        foundVoid = true;
                    }
                }
                assertTrue(foundScored && foundVoid);
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test
    void firstDeliveryWideImmediatelyLocksOver() {
        CricketSimulatorEngine engine = new CricketSimulatorEngine();
        var fresh = CricketSimulatorEngine.createInitialDemoMatch(new Random(7));
        assertFalse(fresh.state().overHasStarted);
        var afterWide = engine.stepWithOutcome(fresh, new BallOutcome(0, 1, "wide", false, false, null, false), new Random(7), Instant.now());
        assertTrue(afterWide.nextMatch().state().overHasStarted, "A wide must lock the over immediately");
    }
}
