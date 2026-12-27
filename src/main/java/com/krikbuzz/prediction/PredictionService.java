package com.krikbuzz.prediction;

import com.krikbuzz.match.BallEventListener;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketRules;
import com.krikbuzz.match.CricketSimulatorEngine;
import com.krikbuzz.match.MatchLockRegistry;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.realtime.MatchWebSocketHub;
import com.krikbuzz.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class PredictionService implements BallEventListener {
    private static final Logger log = LoggerFactory.getLogger(PredictionService.class);

    private final PredictionRepository predictionRepository;
    private final MatchRepository matchRepository;
    private final MatchLockRegistry lockRegistry;
    private final TransactionTemplate txTemplate;
    private final MatchWebSocketHub hub;

    public PredictionService(
            PredictionRepository predictionRepository,
            MatchRepository matchRepository,
            MatchService matchService,
            MatchLockRegistry lockRegistry,
            TransactionTemplate txTemplate,
            MatchWebSocketHub hub
    ) {
        this.predictionRepository = predictionRepository;
        this.matchRepository = matchRepository;
        this.lockRegistry = lockRegistry;
        this.txTemplate = txTemplate;
        this.hub = hub;
        matchService.addListener(this);
    }

    public PredictionDtos.PredictionView placePrediction(
            long userId, String matchId, PredictionDtos.CreatePredictionRequest req
    ) {
        if (!PredictionRules.isValidBucket(req.bucket())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_input", "bucket must be 0-5, 6-10, or 11+");
        }

        // Share the exact same per-match lock + Postgres FOR UPDATE row lock with the simulator
        // so a delivery starting the over can never race past the lock check.
        ReentrantLock lock = lockRegistry.lockFor(matchId);
        lock.lock();
        try {
            return txTemplate.execute(status -> {
                CricketSimulatorEngine.MatchRow row = matchRepository.findByIdForUpdate(matchId)
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId));

                int targetGameNo = resolveAndValidateTargetGame(row, req.innings(), req.over());
                try {
                    return predictionRepository.insert(
                            userId, matchId, targetGameNo, req.innings(), req.over(), req.bucket()
                    );
                } catch (DuplicateKeyException ex) {
                    throw new ApiException(HttpStatus.CONFLICT, "duplicate_prediction",
                            "You already predicted over " + req.over() + " of innings " + req.innings());
                }
            });
        } finally {
            lock.unlock();
        }
    }

    private int resolveAndValidateTargetGame(CricketSimulatorEngine.MatchRow row, int innings, int overNo) {
        int currInnings = row.innings();
        int currOver = CricketRules.currentOverNumber(row.legalBalls());
        boolean overStarted = row.state().overHasStarted;

        if (innings == currInnings) {
            if (overNo < currOver || (overNo == currOver && overStarted)) {
                throw new ApiException(HttpStatus.CONFLICT, "over_locked",
                        "Over " + overNo + " of innings " + innings + " has already started");
            }
            return row.gameNo();
        }
        if (currInnings == 1 && innings == 2) {
            return row.gameNo();
        }
        // During innings 2, predicting innings 1 targets the NEXT game automatically.
        return row.gameNo() + 1;
    }

    public PredictionDtos.LeaderboardResponse getLeaderboard(String matchId) {
        if (matchRepository.findById(matchId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId);
        }
        return new PredictionDtos.LeaderboardResponse(matchId, predictionRepository.findLeaderboard(matchId, 50));
    }

    public List<PredictionDtos.PredictionView> getMyPredictions(String matchId, long userId) {
        if (matchRepository.findById(matchId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId);
        }
        return predictionRepository.findByUser(matchId, userId, 50);
    }

    @Override
    public void onBallCommitted(BallMessage ball) {
        // Predictions score on over completion, not per ball.
    }

    @Override
    public void onOverCompleted(
            String matchId, int gameNo, int innings, int overNo, int overRuns, boolean inningsEnded
    ) {
        try {
            String actualBucket = PredictionRules.bucketForRuns(overRuns);
            Integer scoredCount = txTemplate.execute(status -> {
                var pending = predictionRepository.findPendingForOver(matchId, gameNo, innings, overNo);
                for (var p : pending) {
                    int pts = PredictionRules.scorePoints(p.bucket(), actualBucket);
                    predictionRepository.markScored(p.id(), overRuns, actualBucket, pts);
                }
                if (inningsEnded) {
                    predictionRepository.voidUnplayedOvers(matchId, gameNo, innings, overNo);
                }
                return pending.size();
            });
            if (scoredCount != null && (scoredCount > 0 || inningsEnded)) {
                hub.broadcastEvent(matchId, Map.of(
                        "type", "prediction_result",
                        "matchId", matchId,
                        "gameNo", gameNo,
                        "innings", innings,
                        "over", overNo,
                        "actualRuns", overRuns,
                        "actualBucket", actualBucket,
                        "scoredCount", scoredCount,
                        "ts", Instant.now().toString()
                ));
                List<PredictionDtos.LeaderboardEntry> board = predictionRepository.findLeaderboard(matchId, 50);
                hub.broadcastEvent(matchId, Map.of(
                        "type", "leaderboard",
                        "matchId", matchId,
                        "leaderboard", board,
                        "ts", Instant.now().toString()
                ));
            }
        } catch (Exception ex) {
            log.warn("Failed to score predictions for {} g{} i{} o{}: {}", matchId, gameNo, innings, overNo, ex.getMessage());
        }
    }
}
