package com.krikbuzz.match;

import com.krikbuzz.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class MatchSimulatorScheduler {
    private static final Logger log = LoggerFactory.getLogger(MatchSimulatorScheduler.class);
    private static final String LEASE_NAME = "demo-simulator";

    private final AppProperties properties;
    private final MatchRepository matchRepository;
    private final MatchService matchService;
    private final String instanceId = UUID.randomUUID().toString();
    private final AtomicLong lastSeenSeq = new AtomicLong(-1);

    public MatchSimulatorScheduler(
            AppProperties properties,
            MatchRepository matchRepository,
            MatchService matchService
    ) {
        this.properties = properties;
        this.matchRepository = matchRepository;
        this.matchService = matchService;
    }

    @Scheduled(fixedRateString = "${app.simulator.interval-ms:2500}", initialDelay = 2500)
    public void tick() {
        if (properties.simulator() == null || !properties.simulator().enabled()) {
            return;
        }
        try {
            int leaseSeconds = Math.max(5, properties.simulator().leaseSeconds());
            boolean hasLease = matchRepository.tryAcquireLease(LEASE_NAME, instanceId, leaseSeconds);
            if (hasLease) {
                BallMessage ball = matchService.bowlOneBall(MatchService.DEMO_MATCH_ID);
                lastSeenSeq.set(ball.seq());
            } else {
                pollAndBroadcastNewBalls();
            }
        } catch (Exception ex) {
            log.warn("Simulator tick failed: {}", ex.getMessage());
        }
    }

    private void pollAndBroadcastNewBalls() {
        long current = lastSeenSeq.get();
        if (current < 0) {
            matchRepository.findById(MatchService.DEMO_MATCH_ID)
                    .ifPresent(row -> lastSeenSeq.set(row.seq()));
            return;
        }
        List<BallMessage> fresh = matchRepository.findBallsSince(MatchService.DEMO_MATCH_ID, current);
        for (BallMessage ball : fresh) {
            matchService.notifyPolledBall(ball);
            lastSeenSeq.accumulateAndGet(ball.seq(), Math::max);
        }
    }

    @Scheduled(fixedDelay = 1_800_000, initialDelay = 120_000)
    public void pruneExpiredBalls() {
        if (properties.simulator() == null || !properties.simulator().enabled()) {
            return;
        }
        int hours = Math.max(1, properties.simulator().retentionHours());
        try {
            int deleted = matchRepository.deleteExpiredBalls(hours);
            if (deleted > 0) {
                log.info("Pruned {} expired ball rows from finished games (retention {}h).", deleted, hours);
            }
        } catch (Exception ex) {
            log.warn("Ball retention cleanup failed: {}", ex.getMessage());
        }
    }
}
