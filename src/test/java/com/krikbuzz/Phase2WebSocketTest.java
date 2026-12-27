package com.krikbuzz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.support.EmbeddedPostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(EmbeddedPostgresTestConfig.class)
class Phase2WebSocketTest {

    @LocalServerPort
    private int port;

    @Autowired
    private MatchService matchService;

    @Autowired
    private com.krikbuzz.realtime.MatchWebSocketHub hub;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void reconnectFromOldSeqWhileLiveBallsBowlHasNoGapDuplicateOrOrderError() throws Exception {
        long startSeq = matchService.getMatch("demo").seq();
        // Bowl 5 initial balls that the reconnecting client "missed".
        for (int i = 0; i < 5; i++) {
            matchService.bowlOneBall("demo");
        }
        long expectedEnd = startSeq + 10;

        List<Long> receivedSeqs = new CopyOnWriteArrayList<>();
        List<JsonNode> nonBallMessages = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> allReceived = new CompletableFuture<>();

        WebSocket.Listener listener = new WebSocket.Listener() {
            private final StringBuilder buf = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    String text = buf.toString();
                    buf.setLength(0);
                    try {
                        JsonNode node = objectMapper.readTree(text);
                        String type = node.path("type").asText();
                        if ("ball".equals(type)) {
                            receivedSeqs.add(node.get("seq").asLong());
                            if (receivedSeqs.size() >= 10) {
                                allReceived.complete(null);
                            }
                        } else {
                            nonBallMessages.add(node);
                        }
                    } catch (Exception e) {
                        allReceived.completeExceptionally(e);
                    }
                }
                webSocket.request(1);
                return null;
            }
        };

        // Connect with old since=startSeq while concurrently bowling 5 more balls!
        URI uri = URI.create("ws://localhost:" + port + "/ws?matchId=demo&since=" + startSeq);
        HttpClient client = HttpClient.newHttpClient();
        CompletableFuture<WebSocket> wsFuture = client.newWebSocketBuilder().buildAsync(uri, listener);

        CompletableFuture<Void> bowling = CompletableFuture.runAsync(() -> {
            for (int i = 0; i < 5; i++) {
                BallMessage b = matchService.bowlOneBall("demo");
                assertNotNull(b);
            }
        });

        WebSocket ws = wsFuture.get(5, TimeUnit.SECONDS);
        bowling.get(5, TimeUnit.SECONDS);
        allReceived.get(5, TimeUnit.SECONDS);
        hub.flushPresence();
        Thread.sleep(100);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);

        // Verify strictly ascending, no gaps, no duplicates.
        assertEquals(10, receivedSeqs.size(), "Expected 10 balls, got: " + receivedSeqs);
        Set<Long> unique = new HashSet<>(receivedSeqs);
        assertEquals(10, unique.size(), "Duplicate seq found: " + receivedSeqs);
        for (int i = 0; i < 10; i++) {
            assertEquals(startSeq + 1 + i, receivedSeqs.get(i), "Wrong seq order: " + receivedSeqs);
        }
        assertEquals(expectedEnd, receivedSeqs.get(9));

        // Verify non-ball messages (presence) do NOT carry a top-level "seq".
        assertFalse(nonBallMessages.isEmpty(), "Expected at least one presence message");
        for (JsonNode msg : nonBallMessages) {
            assertFalse(msg.has("seq"), "Non-ball message must not carry top-level seq: " + msg);
        }
    }
}
