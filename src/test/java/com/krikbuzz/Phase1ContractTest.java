package com.krikbuzz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Phase1ContractTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MatchService matchService;

    @Test
    void healthAcceptsGetAndHeadWithoutAuth() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        mockMvc.perform(head("/api/health"))
                .andExpect(status().isOk());

        long before = System.currentTimeMillis();
        String body = mockMvc.perform(get("/api/time"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.epochMs").isNumber())
                .andReturn().getResponse().getContentAsString();
        long after = System.currentTimeMillis();
        long epochMs = objectMapper.readTree(body).get("epochMs").asLong();
        assertTrue(epochMs >= before - 1000 && epochMs <= after + 1000);
    }

    @Test
    void authSignupAlwaysFanAndEnforcesValidationAndDuplicate409() throws Exception {
        // Attempt privilege escalation by sending role=admin in signup body.
        String signupBody = """
                {"email":"Fan1@Example.com","password":"Password123","name":"Fan One","role":"admin"}
                """;
        String res = mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isString())
                .andExpect(jsonPath("$.user.email").value("fan1@example.com"))
                .andExpect(jsonPath("$.user.role").value("fan"))
                .andExpect(jsonPath("$.user.password").doesNotExist())
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        JsonNode json = objectMapper.readTree(res);
        String fanToken = json.get("token").asText();

        // Duplicate email -> 409
        mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").exists())
                .andExpect(jsonPath("$.message").exists());

        // Invalid email -> 400
        mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"not-an-email","password":"Password123","name":"Bad"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_input"));

        // Wrong password -> 401
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"fan1@example.com","password":"wrong"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").exists());

        // Simulate without auth -> 401
        mockMvc.perform(post("/api/matches/demo/simulate"))
                .andExpect(status().isUnauthorized());

        // Simulate as fan -> 403
        mockMvc.perform(post("/api/matches/demo/simulate")
                        .header("Authorization", "Bearer " + fanToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void matchesBallsAndAdminSimulateContractWorks() throws Exception {
        // Seeded admin logs in
        String loginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"admin@krikbuzz.test","password":"AdminTestPassword123!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("admin"))
                .andReturn().getResponse().getContentAsString();
        String adminToken = objectMapper.readTree(loginRes).get("token").asText();

        // Public matches list includes "demo"
        mockMvc.perform(get("/api/matches"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("demo"));

        // Unknown match -> 404
        mockMvc.perform(get("/api/matches/does-not-exist/balls"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").exists());

        // Simulate 2 balls as admin
        String b1 = mockMvc.perform(post("/api/matches/demo/simulate")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("ball"))
                .andExpect(jsonPath("$.matchId").value("demo"))
                .andExpect(jsonPath("$.score.overs").isString())
                .andReturn().getResponse().getContentAsString();
        long seq1 = objectMapper.readTree(b1).get("seq").asLong();

        String b2 = mockMvc.perform(post("/api/matches/demo/simulate")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long seq2 = objectMapper.readTree(b2).get("seq").asLong();
        assertEquals(seq1 + 1, seq2);

        // Replay balls since seq1 returns seq2 in ascending order
        mockMvc.perform(get("/api/matches/demo/balls?since=" + seq1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balls[0].seq").value(seq2));
    }

    @Test
    void concurrentSimulateNeverDuplicatesOrSkipsSeq() {
        long startSeq = matchService.getMatch("demo").seq();
        int count = 12;
        List<CompletableFuture<BallMessage>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            futures.add(CompletableFuture.supplyAsync(() -> matchService.bowlOneBall("demo")));
        }
        Set<Long> seen = new HashSet<>();
        for (var f : futures) {
            seen.add(f.join().seq());
        }
        assertEquals(count, seen.size());
        for (long expected = startSeq + 1; expected <= startSeq + count; expected++) {
            assertTrue(seen.contains(expected), "Missing seq " + expected);
        }
    }
}
