package com.krikbuzz.prediction;

import java.util.List;

public final class PredictionRules {
    public static final List<String> BUCKETS = List.of("0-5", "6-10", "11+");

    private PredictionRules() {}

    public static boolean isValidBucket(String bucket) {
        return bucket != null && BUCKETS.contains(bucket);
    }

    public static String bucketForRuns(int totalRunsIncludingExtras) {
        if (totalRunsIncludingExtras <= 5) {
            return "0-5";
        }
        if (totalRunsIncludingExtras <= 10) {
            return "6-10";
        }
        return "11+";
    }

    public static int scorePoints(String predictedBucket, String actualBucket) {
        int pi = BUCKETS.indexOf(predictedBucket);
        int ai = BUCKETS.indexOf(actualBucket);
        if (pi < 0 || ai < 0) {
            return 0;
        }
        int diff = Math.abs(pi - ai);
        if (diff == 0) {
            return 10;
        }
        if (diff == 1) {
            return 3;
        }
        return 0;
    }
}
