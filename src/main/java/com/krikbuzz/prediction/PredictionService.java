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
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class PredictionService implements BallEventListener, ApplicationRunner {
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

    @Override
    public void run(ApplicationArguments args) {
        reconcilePendingPredictions();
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

                int targetGameNo = resolveAndValidateTargetGame(row, req.innings(), req.over(), req.gameNo());
                try {
                    return predictionRepository.insert(
                            userId, matchId, targetGameNo, req.innings(), req.over(), req.bucket()
                    );
                } catch (DuplicateKeyException ex) {
                    throw new ApiException(HttpStatus.CONFLICT, "duplicate_prediction",
                            "You already predicted over " + req.over() + " of innings " + req.innings() + " (game " + targetGameNo + ")");
                }
            });
        } finally {
            lock.unlock();
        }
    }

    private int resolveAndValidateTargetGame(
            CricketSimulatorEngine.MatchRow row, int innings, int overNo, Integer requestedGameNo
    ) {
        int currGame = row.gameNo();
        int targetGame = requestedGameNo == null ? currGame : requestedGameNo;

        if (targetGame < currGame) {
            throw new ApiException(HttpStatus.CONFLICT, "over_locked",
                    "Game " + targetGame + " has already finished");
        }
        if (targetGame > currGame + 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_input",
                    "You can only predict the current game or next game (" + (currGame + 1) + ")");
        }
        if (targetGame == currGame + 1) {
            // Next game has not started yet; any innings/over is open.
            return targetGame;
        }

        // targetGame == currGame
        int currInnings = row.innings();
        int currOver = CricketRules.currentOverNumber(row.legalBalls());
        boolean overStarted = row.state().overHasStarted;

        if (innings < currInnings) {
            throw new ApiException(HttpStatus.CONFLICT, "over_locked",
                    "Innings " + innings + " of game " + currGame + " is already finished");
        }
        if (innings == currInnings) {
            if (overNo < currOver || (overNo == currOver && overStarted)) {
                throw new ApiException(HttpStatus.CONFLICT, "over_locked",
                        "Over " + overNo + " of innings " + innings + " has already started");
            }
        }
        return targetGame;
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

    /**
     * Repeatable, idempotent recovery sweep: scores or voids any pending predictions
     * whose over already finished (e.g. if the server crashed between saving the last
     * ball of an over and calling onOverCompleted).
     */
    @Scheduled(fixedDelay = 30_000, initialDelay = 15_000)
    public int reconcilePendingPredictions() {
        List<PredictionRepository.PendingGroup> groups;
        try {
            groups = predictionRepository.findDistinctPendingGroups();
        } catch (Exception ex) {
            log.debug("Recovery sweep skipped: {}", ex.getMessage());
            return 0;
        }
        int touched = 0;
        Set<String> updatedMatches = new HashSet<>();

        for (var g : groups) {
            var matchOpt = matchRepository.findById(g.matchId());
            if (matchOpt.isEmpty()) {
                continue;
            }
            var m = matchOpt.get();
            int currOver = CricketRules.currentOverNumber(m.legalBalls());
            boolean finished = g.gameNo() < m.gameNo()
                    || (g.gameNo() == m.gameNo() && g.innings() < m.innings())
                    || (g.gameNo() == m.gameNo() && g.innings() == m.innings() && g.overNo() < currOver);
            if (!finished) {
                continue;
            }
            int[] stats = predictionRepository.sumBallsForOver(g.matchId(), g.gameNo(), g.innings(), g.overNo());
            int ballCount = stats[0];
            int totalRuns = stats[1];

            if (ballCount > 0) {
                String actualBucket = PredictionRules.bucketForRuns(totalRuns);
                Integer count = txTemplate.execute(s -> {
                    var pending = predictionRepository.findPendingForOver(g.matchId(), g.gameNo(), g.innings(), g.overNo());
                    for (var p : pending) {
                        predictionRepository.markScored(p.id(), totalRuns, actualBucket,
                                PredictionRules.scorePoints(p.bucket(), actualBucket));
                    }
                    return pending.size();
                });
                if (count != null && count > 0) {
                    touched += count;
                    updatedMatches.add(g.matchId());
                }
            } else {
                int voided = predictionRepository.voidOver(g.matchId(), g.gameNo(), g.innings(), g.overNo());
                if (voided > 0) {
                    touched += voided;
                    updatedMatches.add(g.matchId());
                }
            }
        }

        for (String matchId : updatedMatches) {
            List<PredictionDtos.LeaderboardEntry> board = predictionRepository.findLeaderboard(matchId, 50);
            hub.broadcastEvent(matchId, Map.of(
                    "type", "leaderboard",
                    "matchId", matchId,
                    "leaderboard", board,
                    "ts", Instant.now().toString()
            ));
        }
        if (touched > 0) {
            log.info("Recovery sweep reconciled {} pending predictions.", touched);
        }
        return touched;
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
