package com.krikbuzz.match;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MatchState {
    public Map<String, BatterStat> batters = new LinkedHashMap<>();
    public Map<String, BowlerStat> bowlers = new LinkedHashMap<>();
    public List<FallOfWicket> fallOfWickets = new ArrayList<>();
    public List<String> currentOverBalls = new ArrayList<>();
    public int nextBatterIndex = 2;
    public int partnershipRuns = 0;
    public int partnershipBalls = 0;
    public int extrasTotal = 0;
    public InningsSnapshot innings1;
    public String lastResult;
    public int currentOverRuns = 0;
    public boolean overHasStarted = false;

    public static class BatterStat {
        public String name;
        public int runs;
        public int balls;
        public int fours;
        public int sixes;
        public boolean out;
        public String dismissal;

        public BatterStat() {}

        public BatterStat(String name) {
            this.name = name;
        }
    }

    public static class BowlerStat {
        public String name;
        public int legalBalls;
        public int runsConceded;
        public int wickets;

        public BowlerStat() {}

        public BowlerStat(String name) {
            this.name = name;
        }
    }

    public record FallOfWicket(int wicketNo, int runs, String overs, String batter) {}

    public record InningsSnapshot(
            String battingTeam,
            String bowlingTeam,
            int runs,
            int wickets,
            String overs,
            double runRate,
            int extras,
            List<BatterStat> batting,
            List<BowlerStat> bowling,
            List<FallOfWicket> fallOfWickets
    ) {}

    public static MatchState freshInnings(String battingTeam, String bowlingTeam, InningsSnapshot previousInnings1, String lastResult) {
        MatchState state = new MatchState();
        List<String> battingSquad = CricketTeams.squadFor(battingTeam);
        for (String p : battingSquad) {
            state.batters.put(p, new BatterStat(p));
        }
        for (String b : CricketTeams.bowlersFor(bowlingTeam)) {
            state.bowlers.put(b, new BowlerStat(b));
        }
        state.nextBatterIndex = 2;
        state.innings1 = previousInnings1;
        state.lastResult = lastResult;
        return state;
    }

    public BatterStat batter(String name) {
        return batters.computeIfAbsent(name, BatterStat::new);
    }

    public BowlerStat bowler(String name) {
        return bowlers.computeIfAbsent(name, BowlerStat::new);
    }
}
