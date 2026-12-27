package com.krikbuzz.match;

import com.krikbuzz.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class MatchService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(MatchService.class);
    public static final String DEMO_MATCH_ID = "demo";

    private final MatchRepository matchRepository;
    private final MatchLockRegistry lockRegistry;
    private final TransactionTemplate txTemplate;
    private final CricketSimulatorEngine engine = new CricketSimulatorEngine();
    private final Random rng = new Random();
    private final List<BallEventListener> listeners = new CopyOnWriteArrayList<>();

    public MatchService(MatchRepository matchRepository, MatchLockRegistry lockRegistry, TransactionTemplate txTemplate) {
        this.matchRepository = matchRepository;
        this.lockRegistry = lockRegistry;
        this.txTemplate = txTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureDemoMatch();
    }

    public void ensureDemoMatch() {
        CricketSimulatorEngine.MatchRow initial = CricketSimulatorEngine.createInitialDemoMatch(rng);
        matchRepository.insertMatchIfAbsent(initial);
    }

    public void addListener(BallEventListener listener) {
        listeners.add(listener);
    }

    public List<MatchDtos.MatchSummary> listMatches() {
        return matchRepository.findAllSummaries();
    }

    public MatchDtos.MatchSummary getMatch(String matchId) {
        CricketSimulatorEngine.MatchRow row = matchRepository.findById(matchId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId));
        return toSummary(row);
    }

    public MatchDtos.ScorecardResponse getScorecard(String matchId) {
        CricketSimulatorEngine.MatchRow row = matchRepository.findById(matchId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId));
        MatchState state = row.state();
        return new MatchDtos.ScorecardResponse(
                toSummary(row),
                List.copyOf(state.batters.values()),
                List.copyOf(state.bowlers.values()),
                List.copyOf(state.fallOfWickets),
                state.extrasTotal,
                state.partnershipRuns,
                state.partnershipBalls,
                state.innings1
        );
    }

    public MatchDtos.BallsResponse getBallsSince(String matchId, long sinceSeq) {
        ensureMatchExists(matchId);
        long safeSince = Math.max(0, sinceSeq);
        List<BallMessage> balls = matchRepository.findBallsSince(matchId, safeSince);
        return new MatchDtos.BallsResponse(balls);
    }

    public BallMessage bowlOneBall(String matchId) {
        ReentrantLock lock = lockRegistry.lockFor(matchId);
        lock.lock();
        CricketSimulatorEngine.SimulationStep step;
        try {
            // Save ball + update match state atomically; broadcast only AFTER commit completes.
            step = txTemplate.execute(status -> {
                CricketSimulatorEngine.MatchRow current = matchRepository.findByIdForUpdate(matchId)
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId));
                CricketSimulatorEngine.SimulationStep s = engine.step(current, rng, Instant.now());
                boolean isLegal = !"wide".equals(s.ball().extraType()) && !"no-ball".equals(s.ball().extraType());
                matchRepository.insertBall(s.ball(), isLegal);
                matchRepository.updateMatch(s.nextMatch());
                return s;
            });
        } finally {
            lock.unlock();
        }
        if (step == null) {
            throw new IllegalStateException("Simulation step returned null");
        }
        notifyListeners(step);
        return step.ball();
    }

    public void notifyPolledBall(BallMessage ball) {
        for (BallEventListener listener : listeners) {
            try {
                listener.onBallCommitted(ball);
            } catch (Exception ex) {
                log.warn("Listener failed on polled ball seq={}", ball.seq(), ex);
            }
        }
    }

    private void notifyListeners(CricketSimulatorEngine.SimulationStep step) {
        BallMessage ball = step.ball();
        for (BallEventListener listener : listeners) {
            try {
                listener.onBallCommitted(ball);
                if (step.overEnded()) {
                    listener.onOverCompleted(
                            ball.matchId(), step.completedGameNo(), step.completedInnings(),
                            step.completedOverNo(), step.completedOverRuns(), step.inningsEnded()
                    );
                }
                if (step.inningsEnded()) {
                    MatchState.InningsSnapshot snap = step.nextMatch().state().innings1;
                    listener.onInningsEnded(
                            ball.matchId(), step.completedGameNo(), step.completedInnings(),
                            snap, step.nextMatch().state().lastResult
                    );
                }
            } catch (Exception ex) {
                log.warn("BallEventListener error for seq={}", ball.seq(), ex);
            }
        }
    }

    private void ensureMatchExists(String matchId) {
        if (matchRepository.findById(matchId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId);
        }
    }

    private MatchDtos.MatchSummary toSummary(CricketSimulatorEngine.MatchRow row) {
        BallMessage.Score score = new BallMessage.Score(
                row.runs(), row.wickets(), CricketRules.formatOvers(row.legalBalls()),
                CricketRules.calculateRunRate(row.runs(), row.legalBalls()), row.target()
        );
        return new MatchDtos.MatchSummary(
                row.id(),
                row.title(),
                row.status(),
                row.teamA(),
                row.teamB(),
                row.gameNo(),
                row.innings(),
                row.seq(),
                row.battingTeam(),
                row.bowlingTeam(),
                row.striker(),
                row.nonStriker(),
                row.currentBowler(),
                score,
                row.state().currentOverBalls == null ? List.of() : List.copyOf(row.state().currentOverBalls),
                row.state().lastResult,
                Instant.now().toString()
        );
    }
}
