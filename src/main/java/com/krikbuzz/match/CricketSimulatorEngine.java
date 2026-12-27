package com.krikbuzz.match;

import java.time.Instant;
import java.util.List;
import java.util.Random;

/**
 * Pure cricket match state machine. Kept free of Spring and JDBC so unit tests
 * can verify strike rotation, extras, bowler quotas, all-out, chase end, and
 * game looping deterministically.
 */
public class CricketSimulatorEngine {
    private static final List<String> WICKET_TYPES = List.of(
            "bowled", "caught", "lbw", "run out", "stumped", "hit wicket"
    );

    public record MatchRow(
            String id,
            String title,
            String status,
            String teamA,
            String teamB,
            int gameNo,
            int innings,
            long seq,
            int runs,
            int wickets,
            int legalBalls,
            Integer target,
            String battingTeam,
            String bowlingTeam,
            String striker,
            String nonStriker,
            String currentBowler,
            String previousBowler,
            MatchState state
    ) {}

    public record SimulationStep(
            BallMessage ball,
            MatchRow nextMatch,
            boolean overEnded,
            int completedOverNo,
            int completedOverRuns,
            int completedGameNo,
            int completedInnings,
            boolean inningsEnded,
            boolean gameEnded,
            MatchState.InningsSnapshot completedSnapshot
    ) {
        public SimulationStep(
                BallMessage ball, MatchRow nextMatch, boolean overEnded,
                int completedOverNo, int completedOverRuns, int completedGameNo,
                int completedInnings, boolean inningsEnded, boolean gameEnded
        ) {
            this(ball, nextMatch, overEnded, completedOverNo, completedOverRuns,
                    completedGameNo, completedInnings, inningsEnded, gameEnded, null);
        }
    }

    public SimulationStep step(MatchRow current, Random rng, Instant now) {
        return stepWithOutcome(current, rollOutcome(rng), rng, now);
    }

    public SimulationStep stepWithOutcome(MatchRow current, BallOutcome outcome, Random rng, Instant now) {
        MatchState state = current.state();
        int ballOverNo = CricketRules.currentOverNumber(current.legalBalls());
        int ballInOver = CricketRules.ballInOverAfter(current.legalBalls(), outcome.legal());

        String batter = current.striker();
        String nonStriker = current.nonStriker();
        String bowler = current.currentBowler();
        String previousBowler = current.previousBowler();

        long nextSeq = current.seq() + 1;
        int newRuns = current.runs() + outcome.totalRuns();
        int newWickets = current.wickets();
        int newLegalBalls = current.legalBalls() + (outcome.legal() ? 1 : 0);

        MatchState.BatterStat batterStat = state.batter(batter);
        MatchState.BowlerStat bowlerStat = state.bowler(bowler);

        // Wides do not count as balls faced by the batter.
        if (!"wide".equals(outcome.extraType())) {
            batterStat.balls++;
            state.partnershipBalls++;
        }
        if (outcome.batRuns() > 0) {
            batterStat.runs += outcome.batRuns();
            if (outcome.batRuns() == 4) {
                batterStat.fours++;
            } else if (outcome.batRuns() == 6) {
                batterStat.sixes++;
            }
        }
        state.extrasTotal += outcome.extras();
        state.partnershipRuns += outcome.totalRuns();
        state.currentOverRuns += outcome.totalRuns();
        state.overHasStarted = true;
        state.currentOverBalls.add(outcome.shortLabel());

        if (outcome.legal()) {
            bowlerStat.legalBalls++;
        }
        // Byes and leg-byes are team extras, not charged to the bowler.
        if (!"bye".equals(outcome.extraType()) && !"leg-bye".equals(outcome.extraType())) {
            bowlerStat.runsConceded += outcome.totalRuns();
        }

        String dismissedBatter = null;
        if (outcome.wicket()) {
            newWickets++;
            dismissedBatter = outcome.nonStrikerRunOut() ? nonStriker : batter;
            MatchState.BatterStat dismissed = state.batter(dismissedBatter);
            dismissed.out = true;
            dismissed.dismissal = outcome.wicketType() + " b " + bowler;
            if (!"run out".equals(outcome.wicketType())) {
                bowlerStat.wickets++;
            }
            state.fallOfWickets.add(new MatchState.FallOfWicket(
                    newWickets, newRuns, CricketRules.formatOvers(newLegalBalls), dismissedBatter
            ));
            state.partnershipRuns = 0;
            state.partnershipBalls = 0;
        }

        String scoreOvers = CricketRules.formatOvers(newLegalBalls);
        double runRate = CricketRules.calculateRunRate(newRuns, newLegalBalls);
        BallMessage.Score ballScore = new BallMessage.Score(newRuns, newWickets, scoreOvers, runRate, current.target());

        String commentary = templateCommentary(batter, bowler, outcome, dismissedBatter, ballScore);
        BallMessage ball = new BallMessage(
                "ball",
                nextSeq,
                current.id(),
                current.gameNo(),
                current.innings(),
                ballOverNo,
                ballInOver,
                batter,
                bowler,
                outcome.batRuns(),
                outcome.extras(),
                outcome.extraType(),
                outcome.wicket(),
                outcome.wicketType(),
                ballScore,
                commentary,
                "template",
                now.toString()
        );

        // Update crease positions (before checking innings transition).
        String nextStriker = batter;
        String nextNonStriker = nonStriker;
        if (outcome.wicket() && newWickets < CricketRules.MAX_WICKETS) {
            List<String> squad = CricketTeams.squadFor(current.battingTeam());
            String incoming = squad.get(state.nextBatterIndex++);
            if (outcome.nonStrikerRunOut()) {
                nextNonStriker = incoming;
            } else {
                nextStriker = incoming;
            }
        }
        if (outcome.rotatesStrike()) {
            String tmp = nextStriker;
            nextStriker = nextNonStriker;
            nextNonStriker = tmp;
        }

        boolean overEnded = outcome.legal() && (newLegalBalls % 6 == 0);
        int completedOverRuns = state.currentOverRuns;

        boolean targetReached = current.innings() == 2 && current.target() != null && newRuns >= current.target();
        boolean allOut = newWickets >= CricketRules.MAX_WICKETS;
        boolean oversComplete = newLegalBalls >= CricketRules.MAX_LEGAL_BALLS;
        boolean inningsEnded = targetReached || allOut || oversComplete;

        if (overEnded) {
            String tmp = nextStriker;
            nextStriker = nextNonStriker;
            nextNonStriker = tmp;
            previousBowler = bowler;
            state.currentOverBalls.clear();
            state.currentOverRuns = 0;
            state.overHasStarted = false;
            if (!inningsEnded) {
                bowler = pickNextBowler(current.bowlingTeam(), state, previousBowler, rng);
            }
        }

        if (!inningsEnded) {
            MatchRow next = new MatchRow(
                    current.id(),
                    current.title(),
                    "live",
                    current.teamA(),
                    current.teamB(),
                    current.gameNo(),
                    current.innings(),
                    nextSeq,
                    newRuns,
                    newWickets,
                    newLegalBalls,
                    current.target(),
                    current.battingTeam(),
                    current.bowlingTeam(),
                    nextStriker,
                    nextNonStriker,
                    bowler,
                    previousBowler,
                    state
            );
            return new SimulationStep(ball, next, overEnded, ballOverNo, completedOverRuns,
                    current.gameNo(), current.innings(), false, false);
        }

        if (current.innings() == 1) {
            // Transition straight to innings 2 so the next 2.5s tick bowls immediately without a long gap.
            MatchState.InningsSnapshot snap = new MatchState.InningsSnapshot(
                    current.battingTeam(),
                    current.bowlingTeam(),
                    newRuns,
                    newWickets,
                    scoreOvers,
                    runRate,
                    state.extrasTotal,
                    List.copyOf(state.batters.values()),
                    List.copyOf(state.bowlers.values()),
                    List.copyOf(state.fallOfWickets)
            );
            String newBatting = current.bowlingTeam();
            String newBowling = current.battingTeam();
            int nextTarget = newRuns + 1;
            MatchState nextState = MatchState.freshInnings(newBatting, newBowling, snap, state.lastResult);
            List<String> newBattingSquad = CricketTeams.squadFor(newBatting);
            String newBowler = pickNextBowler(newBowling, nextState, null, rng);

            MatchRow next = new MatchRow(
                    current.id(),
                    current.title(),
                    "live",
                    current.teamA(),
                    current.teamB(),
                    current.gameNo(),
                    2,
                    nextSeq,
                    0,
                    0,
                    0,
                    nextTarget,
                    newBatting,
                    newBowling,
                    newBattingSquad.get(0),
                    newBattingSquad.get(1),
                    newBowler,
                    null,
                    nextState
            );
            return new SimulationStep(ball, next, true, ballOverNo, completedOverRuns,
                    current.gameNo(), 1, true, false, snap);
        }

        // Innings 2 ended -> compute result and loop into gameNo + 1, keeping seq increasing forever.
        MatchState.InningsSnapshot snap2 = new MatchState.InningsSnapshot(
                current.battingTeam(),
                current.bowlingTeam(),
                newRuns,
                newWickets,
                scoreOvers,
                runRate,
                state.extrasTotal,
                List.copyOf(state.batters.values()),
                List.copyOf(state.bowlers.values()),
                List.copyOf(state.fallOfWickets)
        );
        String result = buildResultText(current.battingTeam(), current.bowlingTeam(), newRuns, newWickets, current.target());
        // Swap who bats first in the next game for variety.
        String nextFirstBat = current.gameNo() % 2 == 1 ? current.teamB() : current.teamA();
        String nextFirstBowl = nextFirstBat.equals(current.teamA()) ? current.teamB() : current.teamA();
        MatchState nextState = MatchState.freshInnings(nextFirstBat, nextFirstBowl, null, result);
        List<String> firstBatSquad = CricketTeams.squadFor(nextFirstBat);
        String openingBowler = pickNextBowler(nextFirstBowl, nextState, null, rng);

        MatchRow next = new MatchRow(
                current.id(),
                current.title(),
                "live",
                current.teamA(),
                current.teamB(),
                current.gameNo() + 1,
                1,
                nextSeq,
                0,
                0,
                0,
                null,
                nextFirstBat,
                nextFirstBowl,
                firstBatSquad.get(0),
                firstBatSquad.get(1),
                openingBowler,
                null,
                nextState
        );
        return new SimulationStep(ball, next, true, ballOverNo, completedOverRuns,
                current.gameNo(), 2, true, true, snap2);
    }

    public BallOutcome rollOutcome(Random rng) {
        int roll = rng.nextInt(100);
        if (roll < 30) {
            return new BallOutcome(0, 0, null, true, false, null, false);
        } else if (roll < 59) {
            return new BallOutcome(1, 0, null, true, false, null, false);
        } else if (roll < 70) {
            return new BallOutcome(2, 0, null, true, false, null, false);
        } else if (roll < 73) {
            return new BallOutcome(3, 0, null, true, false, null, false);
        } else if (roll < 83) {
            return new BallOutcome(4, 0, null, true, false, null, false);
        } else if (roll < 88) {
            return new BallOutcome(6, 0, null, true, false, null, false);
        } else if (roll < 91) {
            return new BallOutcome(0, 1, "wide", false, false, null, false);
        } else if (roll < 93) {
            int bonus = rng.nextBoolean() ? 0 : 1;
            return new BallOutcome(bonus, 1, "no-ball", false, false, null, false);
        } else if (roll < 94) {
            int extra = 1 + rng.nextInt(2);
            return new BallOutcome(0, extra, "bye", true, false, null, false);
        } else if (roll < 95) {
            return new BallOutcome(0, 1, "leg-bye", true, false, null, false);
        } else {
            String type = WICKET_TYPES.get(rng.nextInt(WICKET_TYPES.size()));
            boolean nonStrikerOut = "run out".equals(type) && rng.nextInt(4) == 0;
            return new BallOutcome(0, 0, null, true, true, type, nonStrikerOut);
        }
    }

    public String pickNextBowler(String bowlingTeam, MatchState state, String previousBowler, Random rng) {
        List<String> pool = CricketTeams.bowlersFor(bowlingTeam);
        List<String> eligible = pool.stream()
                .filter(name -> !name.equals(previousBowler))
                .filter(name -> state.bowler(name).legalBalls < CricketRules.MAX_BALLS_PER_BOWLER)
                .toList();
        if (eligible.isEmpty()) {
            // Fallback safety: pick anyone who hasn't hit the cap.
            eligible = pool.stream()
                    .filter(name -> state.bowler(name).legalBalls < CricketRules.MAX_BALLS_PER_BOWLER)
                    .toList();
        }
        return eligible.get(rng.nextInt(eligible.size()));
    }

    private String buildResultText(String chasingTeam, String defendingTeam, int runs, int wickets, Integer target) {
        if (target == null) {
            return "Match complete";
        }
        if (runs >= target) {
            int wicketsLeft = Math.max(0, CricketRules.MAX_WICKETS - wickets);
            return chasingTeam + " won by " + wicketsLeft + " wickets";
        }
        int targetScore = target - 1;
        if (runs == targetScore) {
            return "Match tied";
        }
        return defendingTeam + " won by " + (targetScore - runs) + " runs";
    }

    public static String templateCommentary(
            String batter, String bowler, BallOutcome outcome, String dismissedBatter, BallMessage.Score score
    ) {
        if (outcome.wicket()) {
            String outName = dismissedBatter != null ? dismissedBatter : batter;
            return "WICKET! " + outName + " is out (" + outcome.wicketType() + ") off " + bowler
                    + ". Score " + score.runs() + "/" + score.wickets() + ".";
        }
        if ("wide".equals(outcome.extraType())) {
            return "Wide ball from " + bowler + " to " + batter + ", " + outcome.extras() + " extra run(s).";
        }
        if ("no-ball".equals(outcome.extraType())) {
            return "No-ball from " + bowler + "! " + outcome.totalRuns() + " run(s) added.";
        }
        if ("bye".equals(outcome.extraType())) {
            return "Through to the keeper, " + outcome.extras() + " bye(s) taken by " + batter + ".";
        }
        if ("leg-bye".equals(outcome.extraType())) {
            return "Off the pads, " + outcome.extras() + " leg-bye(s) to the total.";
        }
        return switch (outcome.batRuns()) {
            case 0 -> "Dot ball. Tight line from " + bowler + " to " + batter + ".";
            case 1 -> batter + " works " + bowler + " away for a single.";
            case 2 -> "Good running by " + batter + ", picks up 2 off " + bowler + ".";
            case 3 -> batter + " finds the gap and runs 3 off " + bowler + ".";
            case 4 -> "FOUR! " + batter + " cracks " + bowler + " to the boundary.";
            case 6 -> "SIX! " + batter + " launches " + bowler + " over the ropes.";
            default -> batter + " scores " + outcome.batRuns() + " off " + bowler + ".";
        };
    }

    public static MatchRow createInitialDemoMatch(Random rng) {
        String teamA = CricketTeams.TEAM_A;
        String teamB = CricketTeams.TEAM_B;
        MatchState state = MatchState.freshInnings(teamA, teamB, null, null);
        List<String> openers = CricketTeams.squadFor(teamA);
        CricketSimulatorEngine helper = new CricketSimulatorEngine();
        String bowler = helper.pickNextBowler(teamB, state, null, rng);
        return new MatchRow(
                "demo",
                teamA + " vs " + teamB,
                "live",
                teamA,
                teamB,
                1,
                1,
                0,
                0,
                0,
                0,
                null,
                teamA,
                teamB,
                openers.get(0),
                openers.get(1),
                bowler,
                null,
                state
        );
    }
}
