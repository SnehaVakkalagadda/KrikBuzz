package com.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.ai.CommentaryGuard;
import com.krikbuzz.ai.CommentaryService;
import com.krikbuzz.ai.InningsSummaryService;
import com.krikbuzz.ai.LlmClient;
import com.krikbuzz.ask.AskMatchService;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.realtime.MatchWebSocketHub;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class FinalFixesTest {

    @Autowired private MatchService matchService;
    @Autowired private MatchRepository matchRepository;
    @Autowired private MatchWebSocketHub hub;
    @Autowired private InningsSummaryService summaryService;
    @Autowired private AskMatchService askMatchService;
    @Autowired private com.krikbuzz.config.AdminSeeder adminSeeder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void commentaryGuardRejectsWrongDuckAndWrongDismissalWording() {
        BallMessage bowledWicket = new BallMessage(
                "ball", 50, "demo", 1, 1, 8, 3,
                "Vihaan Rao", "Dhruv Bansal", 0, 0, null, true, "bowled",
                new BallMessage.Score(65, 3, "7.3", 8.67, null),
                "WICKET!", "template", Instant.now().toString()
        );
        // Vihaan Rao had 24 runs -> "zero" / "duck" MUST be rejected
        assertFalse(CommentaryGuard.isSafeCommentary("Vihaan Rao departs for zero off Dhruv Bansal!", bowledWicket, 24, 15));
        assertFalse(CommentaryGuard.isSafeCommentary("A golden duck for Vihaan Rao!", bowledWicket, 24, 15));
        // "holes out" is ONLY valid for caught, NOT bowled
        assertFalse(CommentaryGuard.isSafeCommentary("Vihaan Rao holes out off Dhruv Bansal!", bowledWicket, 24, 15));
        // Accurate bowled line with real batter runs IS allowed
        assertTrue(CommentaryGuard.isSafeCommentary("Dhruv Bansal rattles the stumps and removes Vihaan Rao for 24!", bowledWicket, 24, 15));
        // Actual duck (0 runs) IS allowed when batterTotalRuns == 0
        assertTrue(CommentaryGuard.isSafeCommentary("Vihaan Rao is clean bowled for a duck by Dhruv Bansal!", bowledWicket, 0, 2));
    }

    @Test
    void libraryValidationRejectsContradictionsAndStartupDeletesBadRows() {
        assertFalse(CommentaryService.isValidLibraryTemplateForSituation("one", "The ball goes to the boundary rope for a single."));
        assertFalse(CommentaryService.isValidLibraryTemplateForSituation("dot", "{batter} clears the fence off {bowler}!"));
        assertFalse(CommentaryService.isValidLibraryTemplateForSituation("four", "{batter} sends {bowler} for a massive maximum!"));
        assertFalse(CommentaryService.isValidLibraryTemplateForSituation("wicket_bowled", "{batter} holes out off {bowler}!"));
        assertTrue(CommentaryService.isValidLibraryTemplateForSituation("four", "{batter} drives {bowler} past the rope for a classy boundary!"));
        assertTrue(CommentaryService.isValidLibraryTemplateForSituation("one", "{batter} taps {bowler} into the gap for a quick single."));

        jdbc.update("DELETE FROM commentary_library");
        jdbc.update("INSERT INTO commentary_library (situation, template_text, source) VALUES ('one', 'The ball goes to the boundary rope for a single.', 'ai_library')");
        jdbc.update("INSERT INTO commentary_library (situation, template_text, source) VALUES ('one', '{batter} pushes {bowler} for a crisp single.', 'ai_library')");

        LlmClient off = new LlmClient() {
            @Override public boolean isConfigured() { return false; }
            @Override public Optional<String> generate(String f, String s, String u, int t, int m) { return Optional.empty(); }
        };
        CommentaryService svc = new CommentaryService(off, matchService, matchRepository, hub, jdbc, objectMapper);
        svc.loadLibraryFromDb();

        Integer remaining = jdbc.queryForObject("SELECT COUNT(*) FROM commentary_library WHERE situation = 'one'", Integer.class);
        assertEquals(1, remaining, "Startup cleanup must delete contradictory library rows and keep valid ones");
    }

    @Test
    void fullGameThroughMatchServiceWithDecoratorSavesBothInningsSummaries() throws Exception {
        var before = matchService.getMatch("demo");
        int startGame = before.gameNo();

        // Ensure a non-identity commentary decorator is active (this previously dropped completedSnapshot!)
        matchService.setCommentaryDecorator(b -> new BallMessage(
                b.type(), b.seq(), b.matchId(), b.gameNo(), b.innings(), b.over(), b.ballInOver(),
                b.batter(), b.bowler(), b.runs(), b.extras(), b.extraType(), b.wicket(), b.wicketType(),
                b.score(), "[decorated] " + b.commentary(), "ai_library", b.ts()
        ));

        try {
            // Bowl until gameNo advances (completes both innings 1 and innings 2 of startGame).
            int guard = 0;
            while (matchService.getMatch("demo").gameNo() == startGame && guard++ < 400) {
                matchService.bowlOneBall("demo");
            }
            assertTrue(matchService.getMatch("demo").gameNo() > startGame, "Expected full game to finish");

            // Wait briefly for the async summary worker thread to commit both rows.
            long deadline = System.currentTimeMillis() + 5000;
            Integer count = 0;
            while (System.currentTimeMillis() < deadline) {
                count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM innings_summaries WHERE match_id = 'demo' AND game_no = ?",
                        Integer.class, startGame
                );
                if (count != null && count == 2) break;
                Thread.sleep(50);
            }
            assertEquals(2, count, "Both innings 1 and innings 2 summaries must be saved for game " + startGame);
        } finally {
            matchService.setCommentaryDecorator(null);
        }
    }

    @Test
    void askRecognizesTeamNamesGenericBowlersAndRefusesViratKohli() {
        var m = matchService.getMatch("demo");

        String battingTeamAns = askMatchService.answer("demo", "How many runs did " + m.battingTeam() + " score?");
        assertTrue(battingTeamAns.contains(m.battingTeam()) && battingTeamAns.contains("/"), battingTeamAns);

        String otherTeam = m.battingTeam().equals("Deccan Hawks") ? "Coastal Sharks" : "Deccan Hawks";
        String otherAns = askMatchService.answer("demo", "How many runs did " + otherTeam + " make?");
        assertTrue(otherAns.contains(otherTeam) && !otherAns.toLowerCase().contains("couldn't find"), otherAns);

        String bowlersAns = askMatchService.answer("demo", "How many wickets did the bowlers take?");
        assertTrue(bowlersAns.toLowerCase().contains("wicket") && !bowlersAns.toLowerCase().contains("couldn't find"), bowlersAns);

        String kohliAns = askMatchService.answer("demo", "How many runs did Virat Kohli score?");
        assertTrue(kohliAns.toLowerCase().contains("only answer questions"), kohliAns);
    }

    @Test
    void runOutForWrongRunsIsRejectedAndLegByeRegexAllowsLegByeOnly() {
        BallMessage runOut = new BallMessage(
                "ball", 88, "demo", 1, 1, 10, 4,
                "Aarav Nair", "Varun Malhotra", 0, 0, null, true, "run out",
                new BallMessage.Score(80, 4, "9.4", 8.28, null),
                "WICKET!", "template", Instant.now().toString()
        );
        // Batter scored 12 -> "run out for 0", "departs for 0", "dismissed for 0" MUST be rejected
        assertFalse(CommentaryGuard.isSafeCommentary("Aarav Nair is run out for 0!", runOut, 12, 9));
        assertFalse(CommentaryGuard.isSafeCommentary("Aarav Nair departs for 0 off Varun Malhotra!", runOut, 12, 9));
        assertFalse(CommentaryGuard.isSafeCommentary("Aarav Nair dismissed for 0!", runOut, 12, 9));
        // Real final runs (12) IS accepted
        assertTrue(CommentaryGuard.isSafeCommentary("Direct hit! Aarav Nair is run out for 12!", runOut, 12, 9));

        // leg_bye library validation allows "leg-bye" / "leg bye", rejects standalone "bye"
        assertTrue(CommentaryService.isValidLibraryTemplateForSituation("leg_bye", "Off the pads of {batter} and they steal a leg-bye off {bowler}!"));
        assertTrue(CommentaryService.isValidLibraryTemplateForSituation("leg_bye", "{bowler} catches the pad of {batter} for a quick leg bye."));
        assertFalse(CommentaryService.isValidLibraryTemplateForSituation("leg_bye", "Through to the keeper, a bye taken by {batter} off {bowler}."));
    }

    @Test
    void demoSeederSeedsHashedAccountsOnlyIfAbsentAndSkipsBlank() {
        assertFalse(adminSeeder.seedAccount("", "secret", "Empty", "fan", "Blank test", "Blank"));
        assertFalse(adminSeeder.seedAccount("demo-skip@example.com", "", "Empty", "fan", "Blank test", "Blank"));

        String fanEmail = "demo-fan-unit-" + System.nanoTime() + "@example.com";
        String adminEmail = "demo-admin-unit-" + System.nanoTime() + "@example.com";

        assertTrue(adminSeeder.seedAccount(fanEmail, "DemoFan@2026", "Demo Fan", "fan", "Demo fan", "Demo Fan"));
        assertFalse(adminSeeder.seedAccount(fanEmail, "OtherPass@2026", "Demo Fan", "fan", "Demo fan", "Demo Fan"));
        assertTrue(adminSeeder.seedAccount(adminEmail, "DemoAdmin@2026", "Demo Admin", "admin", "Demo admin", "Demo Admin"));

        String fanHash = jdbc.queryForObject("SELECT password_hash FROM app_users WHERE email = ?", String.class, fanEmail);
        String fanRole = jdbc.queryForObject("SELECT role FROM app_users WHERE email = ?", String.class, fanEmail);
        String adminRole = jdbc.queryForObject("SELECT role FROM app_users WHERE email = ?", String.class, adminEmail);
        assertTrue(fanHash != null && fanHash.startsWith("$2"));
        assertEquals("fan", fanRole);
        assertEquals("admin", adminRole);
    }
}
