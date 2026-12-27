package com.krikbuzz.match;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CricketSimulatorEngineTest {
    private final CricketSimulatorEngine engine = new CricketSimulatorEngine();

    @Test
    void formatsOversAndRunRateCorrectly() {
        assertEquals("0.0", CricketRules.formatOvers(0));
        assertEquals("0.4", CricketRules.formatOvers(4));
        assertEquals("1.0", CricketRules.formatOvers(6));
        assertEquals("16.4", CricketRules.formatOvers(100));

        assertEquals(0.0, CricketRules.calculateRunRate(0, 0));
        assertEquals(0.0, CricketRules.calculateRunRate(5, 0));
        assertEquals(9.0, CricketRules.calculateRunRate(9, 6));
        assertEquals(7.5, CricketRules.calculateRunRate(10, 8));
        assertEquals(1, CricketRules.currentOverNumber(0));
        assertEquals(1, CricketRules.currentOverNumber(5));
        assertEquals(2, CricketRules.currentOverNumber(6));
    }

    @Test
    void wideAndNoBallAddRunsWithoutAdvancingLegalBalls() {
        CricketSimulatorEngine.MatchRow m = CricketSimulatorEngine.createInitialDemoMatch(new Random(1));
        String opener = m.striker();

        var wideStep = engine.stepWithOutcome(m, new BallOutcome(0, 1, "wide", false, false, null, false), new Random(1), Instant.now());
        assertEquals(1, wideStep.ball().seq());
        assertEquals(1, wideStep.ball().score().runs());
        assertEquals("0.0", wideStep.ball().score().overs());
        assertEquals(0, wideStep.nextMatch().legalBalls());
        assertEquals(1, wideStep.ball().over());
        assertEquals(0, wideStep.ball().ballInOver());
        assertEquals(opener, wideStep.nextMatch().striker());
        assertEquals(0, wideStep.nextMatch().state().batter(opener).balls);

        var nbStep = engine.stepWithOutcome(wideStep.nextMatch(), new BallOutcome(1, 1, "no-ball", false, false, null, false), new Random(1), Instant.now());
        assertEquals(2, nbStep.ball().seq());
        assertEquals(3, nbStep.ball().score().runs());
        assertEquals("0.0", nbStep.ball().score().overs());
        assertEquals(0, nbStep.nextMatch().legalBalls());
        assertEquals(1, nbStep.nextMatch().state().batter(opener).runs);
        assertEquals(1, nbStep.nextMatch().state().batter(opener).balls);
    }

    @Test
    void strikeRotatesOnOddRunsAndAtEndOfOver() {
        CricketSimulatorEngine.MatchRow m = CricketSimulatorEngine.createInitialDemoMatch(new Random(2));
        String a = m.striker();
        String b = m.nonStriker();

        var s1 = engine.stepWithOutcome(m, new BallOutcome(1, 0, null, true, false, null, false), new Random(2), Instant.now());
        assertEquals(b, s1.nextMatch().striker());
        assertEquals(a, s1.nextMatch().nonStriker());

        // Advance to end of over with dot balls; strike swaps at end of over.
        CricketSimulatorEngine.MatchRow curr = s1.nextMatch();
        String beforeLast = curr.striker();
        String otherBeforeLast = curr.nonStriker();
        String firstBowler = curr.currentBowler();
        for (int i = 0; i < 5; i++) {
            var st = engine.stepWithOutcome(curr, new BallOutcome(0, 0, null, true, false, null, false), new Random(2), Instant.now());
            curr = st.nextMatch();
        }
        assertEquals(6, curr.legalBalls());
        assertEquals(otherBeforeLast, curr.striker());
        assertEquals(beforeLast, curr.nonStriker());
        assertNotEquals(firstBowler, curr.currentBowler());
    }

    @Test
    void byeAndLegByeAdvanceLegalBallsWithoutChargingBowler() {
        CricketSimulatorEngine.MatchRow m = CricketSimulatorEngine.createInitialDemoMatch(new Random(3));
        String bowler = m.currentBowler();

        var byeStep = engine.stepWithOutcome(m, new BallOutcome(0, 2, "bye", true, false, null, false), new Random(3), Instant.now());
        assertEquals(2, byeStep.ball().score().runs());
        assertEquals("0.1", byeStep.ball().score().overs());
        assertEquals(0, byeStep.nextMatch().state().bowler(bowler).runsConceded);
        assertEquals(2, byeStep.nextMatch().state().extrasTotal);

        var lbStep = engine.stepWithOutcome(byeStep.nextMatch(), new BallOutcome(0, 1, "leg-bye", true, false, null, false), new Random(3), Instant.now());
        assertEquals(3, lbStep.ball().score().runs());
        assertEquals("0.2", lbStep.ball().score().overs());
        assertEquals(0, lbStep.nextMatch().state().bowler(bowler).runsConceded);
    }

    @Test
    void allOutEndsInnings1AndChaseTargetEndsGameAndLoopsWithIncreasingSeq() {
        CricketSimulatorEngine.MatchRow curr = CricketSimulatorEngine.createInitialDemoMatch(new Random(4));
        // Score 4 runs then take 10 wickets.
        curr = engine.stepWithOutcome(curr, new BallOutcome(4, 0, null, true, false, null, false), new Random(4), Instant.now()).nextMatch();
        CricketSimulatorEngine.SimulationStep last = null;
        for (int i = 0; i < 10; i++) {
            last = engine.stepWithOutcome(curr, new BallOutcome(0, 0, null, true, true, "bowled", false), new Random(4), Instant.now());
            curr = last.nextMatch();
        }
        assertNotNull(last);
        assertTrue(last.inningsEnded());
        assertFalse(last.gameEnded());
        assertEquals(1, last.ball().innings());
        assertEquals(10, last.ball().score().wickets());
        assertEquals(2, curr.innings());
        assertEquals(5, curr.target());
        assertEquals(0, curr.runs());
        assertEquals(11, curr.seq());

        // Chase the target with a SIX!
        var chase = engine.stepWithOutcome(curr, new BallOutcome(6, 0, null, true, false, null, false), new Random(4), Instant.now());
        assertTrue(chase.inningsEnded());
        assertTrue(chase.gameEnded());
        assertEquals(12, chase.ball().seq());
        assertEquals(2, chase.ball().innings());
        assertEquals(6, chase.ball().score().runs());
        assertEquals(5, chase.ball().score().target());
        // Next game started with seq preserved and gameNo incremented.
        assertEquals(2, chase.nextMatch().gameNo());
        assertEquals(1, chase.nextMatch().innings());
        assertEquals(12, chase.nextMatch().seq());
        assertNull(chase.nextMatch().target());
        assertNotNull(chase.nextMatch().state().lastResult);
    }

    @Test
    void fullMultiGameSimulationNeverViolatesBowlerRulesOrSeq() {
        Random rng = new Random(42);
        CricketSimulatorEngine.MatchRow curr = CricketSimulatorEngine.createInitialDemoMatch(rng);
        long prevSeq = 0;
        Set<Integer> gamesSeen = new HashSet<>();
        for (int i = 0; i < 600; i++) {
            var step = engine.step(curr, rng, Instant.now());
            assertEquals(prevSeq + 1, step.ball().seq());
            prevSeq = step.ball().seq();
            gamesSeen.add(step.ball().gameNo());
            curr = step.nextMatch();
            for (var bowler : curr.state().bowlers.values()) {
                assertTrue(bowler.legalBalls <= CricketRules.MAX_BALLS_PER_BOWLER);
            }
            if (curr.previousBowler() != null && curr.legalBalls() % 6 == 0) {
                assertNotEquals(curr.previousBowler(), curr.currentBowler());
            }
        }
        assertTrue(gamesSeen.size() >= 2, "Expected simulation to roll across at least 2 games");
    }
}
