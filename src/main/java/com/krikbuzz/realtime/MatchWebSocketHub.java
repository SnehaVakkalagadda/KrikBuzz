package com.krikbuzz.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallEventListener;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Plain WebSocket broadcast hub (no STOMP, no SockJS).
 *
 * Gap-free reconnect protocol:
 *   1. Register the ClientSession in buffering mode so live balls arriving
 *      during the DB read are queued instead of lost.
 *   2. Read all DB balls with seq > since (ascending) and enqueue them.
 *   3. Under the session's replay lock, drain the buffer skipping any seq
 *      already sent, then flip the session to live mode.
 *
 * Slow-client isolation:
 *   Each session has a bounded queue drained asynchronously on a shared
 *   4-thread pool. One slow socket never blocks broadcasting to others; if
 *   its queue overflows, it is closed so it can reconnect and replay.
 */
@Component
public class MatchWebSocketHub implements BallEventListener {
    private static final Logger log = LoggerFactory.getLogger(MatchWebSocketHub.class);
    private static final int MAX_CLIENT_QUEUE = 128;

    private final MatchRepository matchRepository;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Set<ClientSession>> matchSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ClientSession> bySessionId = new ConcurrentHashMap<>();
    private final ExecutorService senderPool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "ws-sender");
        t.setDaemon(true);
        return t;
    });

    public MatchWebSocketHub(
            MatchService matchService,
            MatchRepository matchRepository,
            ObjectMapper objectMapper
    ) {
        this.matchRepository = matchRepository;
        this.objectMapper = objectMapper;
        matchService.addListener(this);
    }

    public void register(WebSocketSession ws, String matchId, Long sinceSeq) {
        boolean needsReplay = sinceSeq != null;
        ClientSession client = new ClientSession(ws, matchId, MAX_CLIENT_QUEUE, senderPool, needsReplay);
        bySessionId.put(ws.getId(), client);
        matchSessions.computeIfAbsent(matchId, k -> ConcurrentHashMap.newKeySet()).add(client);

        if (needsReplay) {
            replayAndGoLive(client, Math.max(0L, sinceSeq));
        }
        broadcastPresence(matchId);
    }

    private void replayAndGoLive(ClientSession client, long sinceSeq) {
        // Step 2: load missed balls from DB while incoming live balls accumulate in client's buffer.
        List<BallMessage> missed = matchRepository.findBallsSince(client.matchId(), sinceSeq);
        long lastSent = sinceSeq;
        for (BallMessage ball : missed) {
            client.enqueueText(toJson(ball));
            if (ball.seq() > lastSent) {
                lastSent = ball.seq();
            }
        }
        // Steps 3 & 4: flush buffer skipping duplicates, then atomically switch to live.
        client.flushBufferAndGoLive(lastSent);
    }

    public void unregister(WebSocketSession ws) {
        ClientSession client = bySessionId.remove(ws.getId());
        if (client == null) {
            return;
        }
        Set<ClientSession> set = matchSessions.get(client.matchId());
        if (set != null) {
            set.remove(client);
        }
        broadcastPresence(client.matchId());
    }

    @Override
    public void onBallCommitted(BallMessage ball) {
        Set<ClientSession> set = matchSessions.get(ball.matchId());
        if (set == null || set.isEmpty()) {
            return;
        }
        String json = toJson(ball);
        for (ClientSession client : set) {
            client.onLiveBall(ball.seq(), json);
        }
    }

    public void broadcastEvent(String matchId, Object payload) {
        Set<ClientSession> set = matchSessions.get(matchId);
        if (set == null || set.isEmpty()) {
            return;
        }
        String json = toJson(payload);
        for (ClientSession client : set) {
            client.enqueueText(json);
        }
    }

    public int viewerCount(String matchId) {
        Set<ClientSession> set = matchSessions.get(matchId);
        return set == null ? 0 : set.size();
    }

    public void broadcastPresence(String matchId) {
        int viewers = viewerCount(matchId);
        // Non-ball messages intentionally omit top-level "seq".
        broadcastEvent(matchId, Map.of(
                "type", "presence",
                "matchId", matchId,
                "viewers", viewers,
                "ts", Instant.now().toString()
        ));
    }

    @Scheduled(fixedRate = 20_000, initialDelay = 20_000)
    public void sendHeartbeats() {
        PingMessage ping = new PingMessage(ByteBuffer.wrap(new byte[]{1}));
        for (ClientSession client : bySessionId.values()) {
            client.enqueueFrame(ping);
        }
    }

    public void closeSlowOrBroken(ClientSession client, CloseStatus status) {
        try {
            if (client.socket().isOpen()) {
                client.socket().close(status);
            }
        } catch (IOException ex) {
            log.debug("Failed to close session {}: {}", client.socket().getId(), ex.getMessage());
        } finally {
            unregister(client.socket());
        }
    }

    private String toJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize WebSocket message", e);
        }
    }

    @PreDestroy
    public void shutdown() {
        senderPool.shutdownNow();
    }

    public void handlePong(WebSocketSession session) {
        // Presence / keepalive acknowledged; nothing else needed.
    }
}
