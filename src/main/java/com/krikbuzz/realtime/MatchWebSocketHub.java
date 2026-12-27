package com.krikbuzz.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallEventListener;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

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
 * Gap-free, bounded-memory replay protocol:
 *   1. Register the ClientSession in buffering mode so live balls arriving
 *      during the DB read are captured (or mark dirtyDuringReplay if many arrive).
 *   2. On replayPool, read missed balls from PostgreSQL in pages of 200 and
 *      stream them directly with TCP backpressure (never hits MAX_CLIENT_QUEUE).
 *   3. Atomically drain buffered live balls (or re-page DB if dirtyDuringReplay)
 *      and switch the session to LIVE mode.
 *
 * Slow-client isolation:
 *   LIVE sends go through per-session bounded queues drained by a 4-thread pool.
 *   On overflow, the session is marked closed immediately and receives nothing more.
 */
@Component
public class MatchWebSocketHub implements BallEventListener {
    private static final Logger log = LoggerFactory.getLogger(MatchWebSocketHub.class);
    private static final int MAX_CLIENT_QUEUE = 128;
    private static final int REPLAY_PAGE_SIZE = 200;

    private final MatchRepository matchRepository;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Set<ClientSession>> matchSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ClientSession> bySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> dirtyPresence = new ConcurrentHashMap<>();

    private final ExecutorService senderPool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "ws-sender");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService replayPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "ws-replay");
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
            long safeSince = Math.max(0L, sinceSeq);
            replayPool.execute(() -> replayAndGoLive(client, safeSince));
        } else {
            broadcastPresence(matchId);
        }
    }

    private void replayAndGoLive(ClientSession client, long sinceSeq) {
        long cursor = sinceSeq;
        try {
            while (!client.isClosed()) {
                List<BallMessage> page = matchRepository.findBallsSincePaged(client.matchId(), cursor, REPLAY_PAGE_SIZE);
                for (BallMessage ball : page) {
                    if (!client.sendReplayBall(ball.seq(), toJson(ball))) {
                        return;
                    }
                    cursor = ball.seq();
                }
                if (page.size() < REPLAY_PAGE_SIZE) {
                    ClientSession.ReplayStepResult res = client.tryFinishReplay(cursor);
                    cursor = res.cursor();
                    while (res.status() == ClientSession.ReplayStepStatus.DRAINED_CONTINUE && !client.isClosed()) {
                        res = client.tryFinishReplay(cursor);
                        cursor = res.cursor();
                    }
                    if (res.status() == ClientSession.ReplayStepStatus.DONE) {
                        broadcastPresence(client.matchId());
                        return;
                    }
                    // NEEDS_DB_CATCHUP: many live balls arrived during replay; loop and page them from DB.
                }
            }
        } catch (Exception ex) {
            log.warn("Replay failed for session {}: {}", client.socket().getId(), ex.getMessage());
            client.markClosedAndCloseAsync(CloseStatus.SERVER_ERROR);
        }
    }

    public void unregister(WebSocketSession ws) {
        ClientSession client = bySessionId.remove(ws.getId());
        if (client == null) {
            return;
        }
        client.markClosedAndCloseAsync(CloseStatus.NORMAL);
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

    public void sendPong(WebSocketSession session) {
        ClientSession client = bySessionId.get(session.getId());
        if (client != null) {
            client.enqueueFrame(new TextMessage("{\"type\":\"pong\"}"));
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
        // Coalesce rapid join/leave bursts (e.g. 50 simultaneous connects) so we don't send N^2 frames.
        dirtyPresence.put(matchId, Boolean.TRUE);
    }

    @Scheduled(fixedRate = 2_000, initialDelay = 2_000)
    public void flushPresence() {
        for (String matchId : dirtyPresence.keySet()) {
            if (dirtyPresence.remove(matchId) == null) {
                continue;
            }
            int viewers = viewerCount(matchId);
            // Non-ball messages intentionally omit top-level "seq".
            broadcastEvent(matchId, Map.of(
                    "type", "presence",
                    "matchId", matchId,
                    "viewers", viewers,
                    "ts", Instant.now().toString()
            ));
        }
    }

    @Scheduled(fixedRate = 20_000, initialDelay = 20_000)
    public void sendHeartbeats() {
        for (ClientSession client : bySessionId.values()) {
            // Allocate a fresh PingMessage/ByteBuffer per client; sharing one across sender threads corrupts position/limit.
            client.enqueueFrame(new PingMessage(ByteBuffer.wrap(new byte[]{1})));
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
        replayPool.shutdownNow();
        senderPool.shutdownNow();
    }

    public void handlePong(WebSocketSession session) {
        // Keepalive acknowledged.
    }
}
