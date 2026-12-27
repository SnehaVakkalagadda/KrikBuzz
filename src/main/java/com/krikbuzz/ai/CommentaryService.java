package com.krikbuzz.ai;

import com.krikbuzz.match.BallEventListener;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.realtime.MatchWebSocketHub;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asynchronous commentary enhancer. Never runs on the ball simulation thread:
 * - Pre-seeded/DB library templates serve varied lines for free (`ai_library` or `template`).
 * - Live LLM commentary (`ai_live`) is requested ONLY for wickets and sixes,
 *   ONLY when viewers are connected, and ONLY while daily budget remains.
 */
@Service
public class CommentaryService implements BallEventListener, ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(CommentaryService.class);

    private final LlmClient llmClient;
    private final MatchRepository matchRepository;
    private final MatchWebSocketHub hub;
    private final JdbcTemplate jdbc;
    private final Random rng = new Random();
    private final ConcurrentHashMap<String, List<String>> library = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ai-commentary");
        t.setDaemon(true);
        return t;
    });

    public CommentaryService(
            LlmClient llmClient,
            MatchService matchService,
            MatchRepository matchRepository,
            MatchWebSocketHub hub,
            JdbcTemplate jdbc
    ) {
        this.llmClient = llmClient;
        this.matchRepository = matchRepository;
        this.hub = hub;
        this.jdbc = jdbc;
        matchService.addListener(this);
    }

    @Override
    public void run(ApplicationArguments args) {
        loadLibraryFromDb();
    }

    private void loadLibraryFromDb() {
        try {
            jdbc.query(
                    "SELECT situation, template_text FROM commentary_library",
                    rs -> {
                        library.computeIfAbsent(rs.getString("situation"), k -> new CopyOnWriteArrayList<>())
                                .add(rs.getString("template_text"));
                    }
            );
        } catch (Exception ex) {
            log.debug("Could not load commentary library: {}", ex.getMessage());
        }
    }

    @Override
    public void onBallCommitted(BallMessage ball) {
        // Only run live AI commentary for high-drama events when someone is actually watching.
        boolean bigMoment = ball.wicket() || ball.runs() == 6;
        if (!bigMoment || hub.viewerCount(ball.matchId()) <= 0) {
            return;
        }
        worker.execute(() -> enhanceBall(ball));
    }

    private void enhanceBall(BallMessage ball) {
        try {
            String line = null;
            String source = null;

            if (llmClient.isConfigured()) {
                String system = "You are a crisp T20 cricket commentator. Reply with ONE exciting sentence under 25 words. "
                        + "Use ONLY the exact player names and numbers provided. Do not invent stats.";
                String user = String.format(
                        "Batter: %s, Bowler: %s, Event: %s, Runs: %d, Score: %d/%d (%s overs), Target: %s",
                        ball.batter(), ball.bowler(),
                        ball.wicket() ? "WICKET (" + ball.wicketType() + ")" : "SIX",
                        ball.runs(), ball.score().runs(), ball.score().wickets(),
                        ball.score().overs(), ball.score().target() == null ? "none" : ball.score().target()
                );
                var generated = llmClient.generate("commentary", system, user, 4000);
                if (generated.isPresent() && CommentaryGuard.isSafeCommentary(generated.get(), ball)) {
                    line = generated.get();
                    source = "ai_live";
                }
            }

            if (line == null) {
                String key = situationKey(ball);
                List<String> options = library.get(key);
                if (options != null && !options.isEmpty()) {
                    String tpl = options.get(rng.nextInt(options.size()));
                    String filled = fillTemplate(tpl, ball);
                    if (CommentaryGuard.isSafeCommentary(filled, ball)) {
                        line = filled;
                        source = "ai_library";
                    }
                }
            }

            if (line != null && source != null) {
                matchRepository.updateBallCommentary(ball.matchId(), ball.seq(), line, source);
                // Uses ballSeq (NOT top-level seq) per contract!
                hub.broadcastEvent(ball.matchId(), Map.of(
                        "type", "commentary",
                        "matchId", ball.matchId(),
                        "ballSeq", ball.seq(),
                        "commentary", line,
                        "commentarySource", source,
                        "ts", Instant.now().toString()
                ));
            }
        } catch (Exception ex) {
            log.debug("Commentary worker skipped seq={}: {}", ball.seq(), ex.getMessage());
        }
    }

    public static String situationKey(BallMessage ball) {
        if (ball.wicket()) return "wicket_" + String.valueOf(ball.wicketType()).replace(' ', '_');
        if (ball.extraType() != null) return ball.extraType().replace('-', '_');
        return switch (ball.runs()) {
            case 0 -> "dot";
            case 1 -> "one";
            case 2 -> "two";
            case 3 -> "three";
            case 4 -> "four";
            case 6 -> "six";
            default -> "dot";
        };
    }

    private String fillTemplate(String tpl, BallMessage ball) {
        return tpl
                .replace("{batter}", ball.batter())
                .replace("{bowler}", ball.bowler())
                .replace("{runs}", String.valueOf(ball.runs()))
                .replace("{score}", String.valueOf(ball.score().runs()))
                .replace("{wickets}", String.valueOf(ball.score().wickets()))
                .replace("{overs}", ball.score().overs());
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
    }
}
