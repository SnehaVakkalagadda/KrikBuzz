package com.krikbuzz;

import com.krikbuzz.ai.InningsSummaryService;
import com.krikbuzz.ai.LlmClient;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.match.MatchState;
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
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Item6SummaryTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private MatchService matchService;
    @Autowired private MatchRepository matchRepository;
    @Autowired private MatchWebSocketHub hub;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void rejectsInventedNumbersAndFallsBackToThreeTemplateHighlights() throws Exception {
        LlmClient hallucinating = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> generate(String f, String s, String u, int t, int m) {
                // Invents "999" which is not in the match facts!
                return Optional.of("[\"Team scored 999 runs!\", \"Great batting.\", \"Nice bowling.\"]");
            }
        };
        InningsSummaryService svc = new InningsSummaryService(hallucinating, matchService, matchRepository, hub, jdbc, objectMapper);
        var b1 = new MatchState.BatterStat("Aarav Nair");
        b1.runs = 45; b1.balls = 28; b1.fours = 5; b1.sixes = 2;
        var bw1 = new MatchState.BowlerStat("Devansh Pillai");
        bw1.wickets = 2; bw1.runsConceded = 24; bw1.legalBalls = 24;
        var snap = new MatchState.InningsSnapshot(
                "Deccan Hawks", "Coastal Sharks", 142, 6, "20.0", 7.1, 8,
                List.of(b1), List.of(bw1), List.of()
        );

        var view = svc.createAndBroadcastSummary("demo", 99, 1, snap, null);
        assertEquals(3, view.highlights().size());
        assertEquals("template", view.source(), "Invented number must force template fallback");
        assertTrue(view.highlights().get(0).contains("142/6"));

        mockMvc.perform(get("/api/matches/demo/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summaries[0].highlights.length()").value(3));
    }
}
