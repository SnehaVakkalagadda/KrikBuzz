package com.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.prediction.PredictionService;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Item5PredictionsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MatchService matchService;

    @Autowired
    private PredictionService predictionService;

    @Autowired
    private JdbcTemplate jdbc;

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
    void innings1LockedDuringInnings2ByDefaultAndOptionalGameNoTargetsNextGame() throws Exception {
        String token = signupFan("nextgame");
        var snap = matchService.getMatch("demo");
        int origInnings = snap.innings();
        int origGame = snap.gameNo();

        try {
            // Put demo temporarily in innings 2 of current game
            jdbc.update("UPDATE matches SET innings = 2 WHERE id = 'demo'");

            // Default (no gameNo) for innings 1 MUST return 409 over_locked
            mockMvc.perform(post("/api/matches/demo/predictions")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"innings":1,"over":1,"bucket":"6-10"}
                                    """))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("over_locked"));

            // Explicit gameNo = currentGame + 1 SUCCEEDS for next game!
            mockMvc.perform(post("/api/matches/demo/predictions")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"innings":1,"over":1,"bucket":"6-10","gameNo":%d}
                                    """.formatted(origGame + 1)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.gameNo").value(origGame + 1));
        } finally {
            jdbc.update("UPDATE matches SET innings = ? WHERE id = 'demo'", origInnings);
        }
    }

    @Test
    void recoverySweepScoresOrVoidsOrphanedPendingPredictionsIdempotently() throws Exception {
        String token = signupFan("recover");
        long userId = jdbc.queryForObject(
                "SELECT id FROM app_users WHERE name = 'recover' ORDER BY id DESC LIMIT 1", Long.class);
        var snap = matchService.getMatch("demo");
        int pastGame = 0; // Isolated synthetic game number that never contains simulated balls.

        // Insert a past-game pending prediction with balls (scored) and one without balls (void)
        jdbc.update("""
                INSERT INTO predictions (user_id, match_id, game_no, innings, over_no, bucket, status, points)
                VALUES (?, 'demo', ?, 1, 1, '0-5', 'pending', 0)
                """, userId, pastGame);

        // Seed 2 balls totalling 4 runs for that past over so it scores 10 pts (exact '0-5')
        jdbc.update("""
                INSERT INTO balls (
                    match_id, seq, game_no, innings, over_no, ball_in_over, is_legal,
                    batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                    score_runs, score_wickets, score_overs, score_run_rate, score_target,
                    commentary, commentary_source
                ) VALUES
                ('demo', -1001, ?, 1, 1, 1, true, 'A', 'B', 4, 0, null, false, null, 4, 0, '0.1', 24.0, null, 't', 'template')
                """, pastGame);

        jdbc.update("""
                INSERT INTO predictions (user_id, match_id, game_no, innings, over_no, bucket, status, points)
                VALUES (?, 'demo', ?, 1, 20, '11+', 'pending', 0)
                """, userId, pastGame);

        int reconciled = predictionService.reconcilePendingPredictions();
        assertTrue(reconciled >= 2);
        // Running again is safe & idempotent
        assertEquals(0, predictionService.reconcilePendingPredictions());

        String status1 = jdbc.queryForObject(
                "SELECT status FROM predictions WHERE user_id = ? AND game_no = ? AND over_no = 1", String.class, userId, pastGame);
        int pts1 = jdbc.queryForObject(
                "SELECT points FROM predictions WHERE user_id = ? AND game_no = ? AND over_no = 1", Integer.class, userId, pastGame);
        String status20 = jdbc.queryForObject(
                "SELECT status FROM predictions WHERE user_id = ? AND game_no = ? AND over_no = 20", String.class, userId, pastGame);

        assertEquals("scored", status1);
        assertEquals(10, pts1);
        assertEquals("void", status20);

        // Clean up negative test seq
        jdbc.update("DELETE FROM balls WHERE seq = -1001");
    }
}
