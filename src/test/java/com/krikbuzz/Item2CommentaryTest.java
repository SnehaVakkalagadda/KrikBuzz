package com.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.ai.CommentaryService;
import com.krikbuzz.ai.LlmClient;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.realtime.MatchWebSocketHub;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Item2CommentaryTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MatchService matchService;

    @Autowired
    private MatchRepository matchRepository;

    @Autowired
    private MatchWebSocketHub hub;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void libraryTemplateValidatorAllowsOnlyBatterAndBowlerWithNoNumbers() {
        assertTrue(CommentaryService.isValidLibraryTemplate("{batter} drives {bowler} cleanly through cover for a lovely boundary!"));
        assertFalse(CommentaryService.isValidLibraryTemplate("{batter} hits {bowler} for 4 runs!"));
        assertFalse(CommentaryService.isValidLibraryTemplate("{batter} raises {score} on the board."));
        assertFalse(CommentaryService.isValidLibraryTemplate("Aarav Nair crushes {bowler} over midwicket!"));
        assertFalse(CommentaryService.isValidLibraryTemplate("Too short"));
    }

    @Test
    void seedsMissingSituationsAndSkipsAlreadySeededAndDecoratesBalls() {
        jdbc.update("DELETE FROM commentary_library");
        AtomicInteger calls = new AtomicInteger();
        LlmClient fakeLlm = new LlmClient() {
            @Override
            public boolean isConfigured() { return true; }
            @Override
            public Optional<String> generate(String feature, String sys, String user, int timeoutMs, int maxTokens) {
                calls.incrementAndGet();
                assertTrue(maxTokens >= 1500, "Library seeding must request enough output tokens");
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (String sit : CommentaryService.ALL_SITUATIONS) {
                    if (!user.contains(sit)) continue;
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("\"").append(sit).append("\":[");
                    for (int i = 0; i < 10; i++) {
                        if (i > 0) sb.append(",");
                        sb.append("\"{batter} faces {bowler} in style — crisp cricket action option ")
                                .append((char) ('a' + i)).append(".\"");
                    }
                    sb.append("]");
                }
                sb.append("}");
                return Optional.of(sb.toString());
            }
        };

        CommentaryService svc = new CommentaryService(fakeLlm, matchService, matchRepository, hub, jdbc, objectMapper);
        int inserted = svc.seedMissingSituations();
        assertEquals(160, inserted, "16 situations * 10 lines");
        assertEquals(4, calls.get(), "Should batch 4 situations per LLM call");

        // Second run must NOT call the LLM again (already >= 8 lines per situation).
        int secondInserted = svc.seedMissingSituations();
        assertEquals(0, secondInserted);
        assertEquals(4, calls.get(), "Restart must not waste quota on already-seeded situations");

        // Decorate a regular dot ball without calling the LLM.
        BallMessage dot = new BallMessage(
                "ball", 99999, "demo", 1, 1, 1, 1,
                "Aarav Nair", "Devansh Pillai", 0, 0, null, false, null,
                new BallMessage.Score(0, 0, "0.1", 0.0, null),
                "Dot ball.", "template", Instant.now().toString()
        );
        BallMessage decorated = svc.decorateBallWithLibrary(dot);
        assertEquals("ai_library", decorated.commentarySource());
        assertTrue(decorated.commentary().contains("Aarav Nair"));
        assertTrue(decorated.commentary().contains("Devansh Pillai"));
        assertEquals(4, calls.get(), "Per-ball decoration must never call the LLM");
    }

    @Test
    void commentaryStatsEndpointIsPublicAndReturnsCounts() throws Exception {
        mockMvc.perform(get("/api/matches/demo/commentary-stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ai_live").isNumber())
                .andExpect(jsonPath("$.ai_library").isNumber())
                .andExpect(jsonPath("$.template").isNumber())
                .andExpect(jsonPath("$.libraryLines").isNumber());
    }
}
