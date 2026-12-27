package com.krikbuzz;

import com.krikbuzz.ask.AskIntentParser;
import com.krikbuzz.ask.AskMatchService;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Item4AskMatchTest {

    @Autowired
    private AskMatchService askMatchService;

    @Autowired
    private MatchService matchService;

    @Autowired
    private MatchRepository matchRepository;

    @Test
    void wordBoundariesPreventFalseOutOfScopeMatches() {
        assertNotEquals("out_of_scope", AskIntentParser.matchLocally("Compare innings between the teams").intent());
        assertNotEquals("out_of_scope", AskIntentParser.matchLocally("Who is the better top scorer?").intent());
        assertNotEquals("out_of_scope", AskIntentParser.matchLocally("What is the score? This match is draining!").intent());
        assertEquals("out_of_scope", AskIntentParser.matchLocally("What are the betting odds?").intent());
        assertEquals("out_of_scope", AskIntentParser.matchLocally("Will it rain today?").intent());
    }

    @Test
    void playerSpecificQuestionsFirstNamesMostSixesAndUnknownPlayerRefusalWork() {
        // Seed deterministic batting stats directly onto the match state
        var row = matchRepository.findById("demo").orElseThrow();
        var kabir = row.state().batter("Kabir Deshmukh");
        kabir.runs = 26;
        kabir.balls = 10;
        kabir.sixes = 3;
        kabir.fours = 2;
        var aarav = row.state().batter("Aarav Nair");
        aarav.runs = 12;
        aarav.balls = 8;
        aarav.sixes = 1;
        aarav.fours = 1;
        matchRepository.updateMatch(row);

        // Full name sixes -> returns Kabir's exact count (3), NOT team total (4)
        String fullAnswer = askMatchService.answer("demo", "How many sixes did Kabir Deshmukh hit?");
        assertTrue(fullAnswer.contains("Kabir Deshmukh") && fullAnswer.contains("3 six"), fullAnswer);

        // Unambiguous first name -> matches Kabir Deshmukh
        String firstAnswer = askMatchService.answer("demo", "How many sixes did Kabir hit?");
        assertTrue(firstAnswer.contains("Kabir Deshmukh") && firstAnswer.contains("3 six"), firstAnswer);

        // "Who hit the most sixes?" -> MUST name Kabir Deshmukh, NOT team total
        String mostSixes = askMatchService.answer("demo", "Who hit the most sixes?");
        assertTrue(mostSixes.contains("Kabir Deshmukh") && mostSixes.contains("3 six"), mostSixes);

        // Unknown player -> polite refusal, never returns team stats
        String unknown = askMatchService.answer("demo", "How many sixes did John Doe hit?");
        assertTrue(unknown.toLowerCase().contains("couldn't find") || unknown.toLowerCase().contains("john doe"), unknown);
    }
}
