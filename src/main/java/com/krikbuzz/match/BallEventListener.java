package com.krikbuzz.match;

public interface BallEventListener {
    void onBallCommitted(BallMessage ball);

    default void onOverCompleted(String matchId, int gameNo, int innings, int overNo, int overRuns, boolean inningsEnded) {}

    default void onInningsEnded(String matchId, int gameNo, int innings, MatchState.InningsSnapshot snapshot, String resultText) {}
}
