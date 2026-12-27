package com.krikbuzz.match;

import java.util.List;

public final class MatchDtos {
    private MatchDtos() {}

    public record MatchSummary(
            String id,
            String title,
            String status,
            String teamA,
            String teamB,
            int gameNo,
            int innings,
            long seq,
            String battingTeam,
            String bowlingTeam,
            String striker,
            String nonStriker,
            String currentBowler,
            BallMessage.Score score,
            List<String> currentOverBalls,
            String lastResult,
            String updatedAt
    ) {}

    public record ScorecardResponse(
            MatchSummary match,
            List<MatchState.BatterStat> batting,
            List<MatchState.BowlerStat> bowling,
            List<MatchState.FallOfWicket> fallOfWickets,
            int extras,
            int partnershipRuns,
            int partnershipBalls,
            MatchState.InningsSnapshot innings1
    ) {}

    public record BallsResponse(List<BallMessage> balls) {}
}
