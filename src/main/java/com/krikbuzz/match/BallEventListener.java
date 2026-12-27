package com.krikbuzz.match;

public interface BallEventListener {
    void onBallCommitted(BallMessage ball);

    /**
     * Optional overload providing the striker's cumulative innings runs/balls
     * right after this delivery (needed for accurate live wicket commentary).
     */
    default void onBallCommittedWithContext(BallMessage ball, Integer batterTotalRuns, Integer batterTotalBalls) {
        onBallCommitted(ball);
    }

    default void onOverCompleted(String matchId, int gameNo, int innings, int overNo, int overRuns, boolean inningsEnded) {}

    default void onInningsEnded(String matchId, int gameNo, int innings, MatchState.InningsSnapshot snapshot, String resultText) {}
}
