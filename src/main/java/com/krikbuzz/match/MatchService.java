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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class MatchService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(MatchService.class);
    public static final String DEMO_MATCH_ID = "demo";
    private static final int CATCHUP_PAGE_SIZE = 200;

    private static final class BroadcastState {
        // Separate lock from matchLock so DB commits enqueue in exact order without waiting on listeners.
        final ReentrantLock lock = new ReentrantLock(true);
        final ConcurrentLinkedQueue<CricketSimulatorEngine.SimulationStep> pending = new ConcurrentLinkedQueue<>();
        long lastBroadcastSeq = -1;
    }

    private final MatchRepository matchRepository;
    private final MatchLockRegistry lockRegistry;
    private final TransactionTemplate txTemplate;
    private final CricketSimulatorEngine engine = new CricketSimulatorEngine();
    private final Random rng = new Random();
    private final List<BallEventListener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, BroadcastState> broadcastStates = new ConcurrentHashMap<>();
    private volatile java.util.function.UnaryOperator<BallMessage> commentaryDecorator = java.util.function.UnaryOperator.identity();

    public void setCommentaryDecorator(java.util.function.UnaryOperator<BallMessage> decorator) {
        this.commentaryDecorator = decorator == null ? java.util.function.UnaryOperator.identity() : decorator;
    }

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
        BroadcastState bState = broadcastStateFor(matchId);
        CricketSimulatorEngine.SimulationStep step;
        lock.lock();
        try {
            // Save ball + update match state atomically; enqueue into FIFO broadcast queue only AFTER commit.
            step = txTemplate.execute(status -> {
                CricketSimulatorEngine.MatchRow current = matchRepository.findByIdForUpdate(matchId)
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId));
                CricketSimulatorEngine.SimulationStep s = engine.step(current, rng, Instant.now());
                BallMessage decorated = commentaryDecorator.apply(s.ball());
                CricketSimulatorEngine.SimulationStep finalStep = (decorated == s.ball())
                        ? s
                        : new CricketSimulatorEngine.SimulationStep(
                                decorated, s.nextMatch(), s.overEnded(), s.completedOverNo(),
                                s.completedOverRuns(), s.completedGameNo(), s.completedInnings(),
                                s.inningsEnded(), s.gameEnded(), s.completedSnapshot());
                boolean isLegal = !"wide".equals(finalStep.ball().extraType()) && !"no-ball".equals(finalStep.ball().extraType());
                matchRepository.insertBall(finalStep.ball(), isLegal);
                matchRepository.updateMatch(finalStep.nextMatch());
                return finalStep;
            });
            if (step == null) {
                throw new IllegalStateException("Simulation step returned null");
            }
            // Enqueue while still holding matchLock so FIFO order matches exact committed seq order.
            bState.pending.add(step);
        } finally {
            lock.unlock();
        }
        drainPendingBroadcasts(matchId, bState);
        return step.ball();
    }

    /**
     * Pages through all committed DB balls after sinceSeq, broadcasting them in
     * strict ascending seq order, and returns the highest seq seen.
     */
    public long pollAndBroadcastSince(String matchId, long sinceSeq) {
        long cursor = sinceSeq;
        while (true) {
            List<BallMessage> page = matchRepository.findBallsSincePaged(matchId, cursor, CATCHUP_PAGE_SIZE);
            for (BallMessage ball : page) {
                notifyPolledBall(ball);
                if (ball.seq() > cursor) {
                    cursor = ball.seq();
                }
            }
            if (page.size() < CATCHUP_PAGE_SIZE) {
                return cursor;
            }
        }
    }

    public void notifyPolledBall(BallMessage ball) {
        BroadcastState bState = broadcastStateFor(ball.matchId());
        bState.lock.lock();
        try {
            if (ball.seq() <= bState.lastBroadcastSeq) {
                return;
            }
            bState.lastBroadcastSeq = ball.seq();
            dispatchBall(ball);
        } finally {
            bState.lock.unlock();
        }
    }

    private void drainPendingBroadcasts(String matchId, BroadcastState bState) {
        bState.lock.lock();
        try {
            CricketSimulatorEngine.SimulationStep step;
            while ((step = bState.pending.poll()) != null) {
                long seq = step.ball().seq();
                if (seq <= bState.lastBroadcastSeq) {
                    continue;
                }
                // Lease-handover safety net: if another instance committed balls between our
                // last broadcast and this one, replay them strictly BEFORE broadcasting this seq.
                if (bState.lastBroadcastSeq >= 0 && seq > bState.lastBroadcastSeq + 1) {
                    catchUpGapLocked(matchId, bState, seq);
                }
                bState.lastBroadcastSeq = seq;
                dispatchStep(step);
            }
        } finally {
            bState.lock.unlock();
        }
    }

    private void catchUpGapLocked(String matchId, BroadcastState bState, long beforeSeqExclusive) {
        long cursor = bState.lastBroadcastSeq;
        while (cursor < beforeSeqExclusive - 1) {
            List<BallMessage> gap = matchRepository.findBallsBetweenPaged(
                    matchId, cursor, beforeSeqExclusive, CATCHUP_PAGE_SIZE
            );
            if (gap.isEmpty()) {
                break;
            }
            for (BallMessage missed : gap) {
                bState.lastBroadcastSeq = missed.seq();
                dispatchBall(missed);
                cursor = missed.seq();
            }
            if (gap.size() < CATCHUP_PAGE_SIZE) {
                break;
            }
        }
    }

    private void dispatchBall(BallMessage ball) {
        for (BallEventListener listener : listeners) {
            try {
                listener.onBallCommitted(ball);
            } catch (Exception ex) {
                log.warn("Listener failed on ball seq={}", ball.seq(), ex);
            }
        }
    }

    private void dispatchStep(CricketSimulatorEngine.SimulationStep step) {
        BallMessage ball = step.ball();
        MatchState.BatterStat batterStat = findBatterForStep(step);
        Integer bRuns = batterStat == null ? null : batterStat.runs;
        Integer bBalls = batterStat == null ? null : batterStat.balls;
        for (BallEventListener listener : listeners) {
            try {
                listener.onBallCommittedWithContext(ball, bRuns, bBalls);
                if (step.overEnded()) {
                    listener.onOverCompleted(
                            ball.matchId(), step.completedGameNo(), step.completedInnings(),
                            step.completedOverNo(), step.completedOverRuns(), step.inningsEnded()
                    );
                }
                if (step.inningsEnded()) {
                    MatchState.InningsSnapshot snap = step.completedSnapshot() != null
                            ? step.completedSnapshot()
                            : step.nextMatch().state().innings1;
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

    private MatchState.BatterStat findBatterForStep(CricketSimulatorEngine.SimulationStep step) {
        String name = step.ball().batter();
        if (step.completedSnapshot() != null) {
            for (var b : step.completedSnapshot().batting()) {
                if (name.equals(b.name)) return b;
            }
        }
        return step.nextMatch().state().batters.get(name);
    }

    private BroadcastState broadcastStateFor(String matchId) {
        return broadcastStates.computeIfAbsent(matchId, k -> new BroadcastState());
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
