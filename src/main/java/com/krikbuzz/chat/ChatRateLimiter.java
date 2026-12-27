package com.krikbuzz.chat;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rolling-window rate limiter: max 5 messages per 10 seconds per user (6th gets 429).
 */
@Component
public class ChatRateLimiter {
    private static final int MAX_MESSAGES = 5;
    private static final long WINDOW_MS = 10_000L;

    private final ConcurrentHashMap<Long, ArrayDeque<Long>> buckets = new ConcurrentHashMap<>();

    public boolean allow(long userId) {
        return allowAt(userId, System.currentTimeMillis());
    }

    public boolean allowAt(long userId, long nowMs) {
        ArrayDeque<Long> deque = buckets.computeIfAbsent(userId, id -> new ArrayDeque<>());
        synchronized (deque) {
            long cutoff = nowMs - WINDOW_MS;
            while (!deque.isEmpty() && deque.peekFirst() <= cutoff) {
                deque.pollFirst();
            }
            if (deque.size() >= MAX_MESSAGES) {
                return false;
            }
            deque.addLast(nowMs);
            return true;
        }
    }
}
