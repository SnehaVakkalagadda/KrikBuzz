package com.krikbuzz.match;

public final class CricketRules {
    public static final int MAX_OVERS = 20;
    public static final int MAX_LEGAL_BALLS = MAX_OVERS * 6;
    public static final int MAX_WICKETS = 10;
    public static final int MAX_OVERS_PER_BOWLER = 4;
    public static final int MAX_BALLS_PER_BOWLER = MAX_OVERS_PER_BOWLER * 6;

    private CricketRules() {}

    public static String formatOvers(int legalBalls) {
        int completed = legalBalls / 6;
        int balls = legalBalls % 6;
        return completed + "." + balls;
    }

    public static double calculateRunRate(int runs, int legalBalls) {
        if (legalBalls <= 0) {
            return 0.0;
        }
        double raw = (runs * 6.0) / legalBalls;
        return Math.round(raw * 100.0) / 100.0;
    }

    /** 1-based over number for the delivery about to be bowled given legalBalls completed so far. */
    public static int currentOverNumber(int legalBalls) {
        return (legalBalls / 6) + 1;
    }

    /** 0..6 count of legal balls in the over after this delivery is counted. */
    public static int ballInOverAfter(int priorLegalBalls, boolean isLegal) {
        int completedBefore = priorLegalBalls % 6;
        return isLegal ? completedBefore + 1 : completedBefore;
    }

    public static String predictionBucket(int overRuns) {
        if (overRuns <= 5) {
            return "0-5";
        }
        if (overRuns <= 10) {
            return "6-10";
        }
        return "11+";
    }
}
