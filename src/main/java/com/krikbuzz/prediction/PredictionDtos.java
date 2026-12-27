package com.krikbuzz.prediction;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

public final class PredictionDtos {
    private PredictionDtos() {}

    public record CreatePredictionRequest(
            @NotNull(message = "innings is required")
            @Min(value = 1, message = "innings must be 1 or 2")
            @Max(value = 2, message = "innings must be 1 or 2")
            Integer innings,

            @NotNull(message = "over is required")
            @Min(value = 1, message = "over must be 1 to 20")
            @Max(value = 20, message = "over must be 1 to 20")
            Integer over,

            @NotBlank(message = "bucket is required")
            String bucket,

            // Optional: defaults to current gameNo when omitted. UI passes currentGameNo + 1 for next game.
            Integer gameNo
    ) {
        public CreatePredictionRequest(Integer innings, Integer over, String bucket) {
            this(innings, over, bucket, null);
        }
    }

    public record PredictionView(
            long id,
            String matchId,
            int gameNo,
            int innings,
            int over,
            String bucket,
            String status,
            Integer actualRuns,
            String actualBucket,
            int points,
            String createdAt
    ) {}

    public record LeaderboardEntry(
            int rank,
            long userId,
            String name,
            int points,
            int exactHits,
            int predictions
    ) {}

    public record LeaderboardResponse(
            String matchId,
            List<LeaderboardEntry> leaderboard
    ) {}
}
