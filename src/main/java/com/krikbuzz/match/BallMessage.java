package com.krikbuzz.match;

public record BallMessage(
        String type,
        long seq,
        String matchId,
        int gameNo,
        int innings,
        int over,
        int ballInOver,
        String batter,
        String bowler,
        int runs,
        int extras,
        String extraType,
        boolean wicket,
        String wicketType,
        Score score,
        String commentary,
        String commentarySource,
        String ts
) {
    public record Score(
            int runs,
            int wickets,
            String overs,
            double runRate,
            Integer target
    ) {}
}
