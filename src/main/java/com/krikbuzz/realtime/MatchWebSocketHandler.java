package com.krikbuzz.realtime;

import com.krikbuzz.match.MatchRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;

@Component
public class MatchWebSocketHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(MatchWebSocketHandler.class);

    private final MatchWebSocketHub hub;
    private final MatchRepository matchRepository;

    public MatchWebSocketHandler(MatchWebSocketHub hub, MatchRepository matchRepository) {
        this.hub = hub;
        this.matchRepository = matchRepository;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        URI uri = session.getUri();
        var params = uri == null ? null : UriComponentsBuilder.fromUri(uri).build().getQueryParams();
        String matchId = params != null ? params.getFirst("matchId") : null;
        if (matchId == null || matchId.isBlank()) {
            matchId = "demo";
        }
        if (matchRepository.findById(matchId).isEmpty()) {
            session.close(CloseStatus.BAD_DATA.withReason("unknown_match"));
            return;
        }
        Long since = parseSince(params != null ? params.getFirst("since") : null);
        hub.register(session, matchId, since);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // Lightweight client ping/heartbeat support over JSON text frames.
        String payload = message.getPayload();
        if (payload != null && payload.contains("\"ping\"")) {
            try {
                session.sendMessage(new TextMessage("{\"type\":\"pong\"}"));
            } catch (Exception ex) {
                log.debug("Failed to send pong: {}", ex.getMessage());
            }
        }
    }

    @Override
    protected void handlePongMessage(WebSocketSession session, PongMessage message) {
        hub.handlePong(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        hub.unregister(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        hub.unregister(session);
    }

    private Long parseSince(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
