package com.krikbuzz.match;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Shared per-match lock used by the simulator timer, the admin simulate endpoint,
 * and prediction locking so they serialize cleanly with Postgres FOR UPDATE locks.
 */
@Component
public class MatchLockRegistry {
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public ReentrantLock lockFor(String matchId) {
        return locks.computeIfAbsent(matchId, id -> new ReentrantLock(true));
    }
}
