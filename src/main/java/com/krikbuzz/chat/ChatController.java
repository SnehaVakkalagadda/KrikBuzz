package com.krikbuzz.chat;

import com.krikbuzz.config.AuthUser;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.realtime.MatchWebSocketHub;
import com.krikbuzz.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/matches/{id}/chat")
public class ChatController {
    private final JdbcTemplate jdbc;
    private final MatchRepository matchRepository;
    private final ChatRateLimiter rateLimiter;
    private final ChatModerationService moderationService;
    private final MatchWebSocketHub hub;

    public ChatController(
            JdbcTemplate jdbc,
            MatchRepository matchRepository,
            ChatRateLimiter rateLimiter,
            ChatModerationService moderationService,
            MatchWebSocketHub hub
    ) {
        this.jdbc = jdbc;
        this.matchRepository = matchRepository;
        this.rateLimiter = rateLimiter;
        this.moderationService = moderationService;
        this.hub = hub;
    }

    public record PostChatRequest(
            @NotBlank(message = "text is required")
            @Size(min = 1, max = 300, message = "text must be 1 to 300 characters")
            String text
    ) {}

    public record ChatMessageView(long id, String matchId, long userId, String userName, String text, String createdAt) {}

    @GetMapping
    public Map<String, Object> history(@PathVariable String id) {
        ensureMatch(id);
        List<ChatMessageView> rows = jdbc.query("""
                SELECT id, match_id, user_id, user_name, text, created_at
                FROM chat_messages
                WHERE match_id = ?
                ORDER BY id DESC
                LIMIT 50
                """,
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new ChatMessageView(
                            rs.getLong("id"),
                            rs.getString("match_id"),
                            rs.getLong("user_id"),
                            rs.getString("user_name"),
                            rs.getString("text"),
                            ts == null ? Instant.now().toString() : ts.toInstant().toString()
                    );
                },
                id
        );
        Collections.reverse(rows);
        return Map.of("matchId", id, "messages", rows);
    }

    @PostMapping
    public ResponseEntity<ChatMessageView> post(
            @PathVariable String id,
            @AuthenticationPrincipal AuthUser user,
            @Valid @RequestBody PostChatRequest req
    ) {
        ensureMatch(id);
        // Strict order: login (SecurityConfig) -> length 1-300 -> rate limit (429) -> moderation (422) -> save -> broadcast.
        String text = req.text().trim();
        if (text.isEmpty() || text.length() > 300) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_input", "text must be 1 to 300 characters");
        }
        if (!rateLimiter.allow(user.id())) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                    "Too many messages. Limit is 5 messages per 10 seconds.");
        }
        if (moderationService.isAbusive(text)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "abusive_chat",
                    "Message blocked by chat moderation");
        }

        ChatMessageView saved = jdbc.queryForObject("""
                INSERT INTO chat_messages (match_id, user_id, user_name, text)
                VALUES (?, ?, ?, ?)
                RETURNING id, match_id, user_id, user_name, text, created_at
                """,
                (rs, rowNum) -> new ChatMessageView(
                        rs.getLong("id"),
                        rs.getString("match_id"),
                        rs.getLong("user_id"),
                        rs.getString("user_name"),
                        rs.getString("text"),
                        rs.getTimestamp("created_at").toInstant().toString()
                ),
                id, user.id(), user.name(), text
        );

        hub.broadcastEvent(id, Map.of(
                "type", "chat",
                "matchId", id,
                "message", saved,
                "ts", Instant.now().toString()
        ));
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    private void ensureMatch(String matchId) {
        if (matchRepository.findById(matchId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId);
        }
    }
}
