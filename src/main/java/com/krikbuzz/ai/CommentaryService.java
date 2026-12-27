package com.krikbuzz.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallEventListener;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketTeams;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asynchronous AI commentary service:
 * - On startup (in the background), seeds ~10 varied lines per missing situation into
 *   commentary_library using batched LLM calls (only 4 calls total when empty; 0 calls on restart!).
 * - Every ball reads a filled line from the in-memory library cache (<0.01ms, no DB/LLM delay).
 * - Wickets and sixes request a fresh ai_live line ONLY when viewers are connected and budget remains.
 */
@Service
public class CommentaryService implements BallEventListener, ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(CommentaryService.class);
    public static final int TARGET_LINES_PER_SITUATION = 10;
    public static final int MIN_LINES_TO_SKIP_SEED = 8;

    public static final List<String> ALL_SITUATIONS = List.of(
            "dot", "one", "two", "three", "four", "six",
            "wide", "no_ball", "bye", "leg_bye",
            "wicket_bowled", "wicket_caught", "wicket_lbw",
            "wicket_run_out", "wicket_stumped", "wicket_hit_wicket"
    );

    private static final Pattern DIGIT_PATTERN = Pattern.compile("\\d");
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{([^}]+)}");

    private final LlmClient llmClient;
    private final MatchRepository matchRepository;
    private final MatchWebSocketHub hub;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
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
            JdbcTemplate jdbc,
            ObjectMapper objectMapper
    ) {
        this.llmClient = llmClient;
        this.matchRepository = matchRepository;
        this.hub = hub;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        matchService.addListener(this);
        matchService.setCommentaryDecorator(this::decorateBallWithLibrary);
    }

    @Override
    public void run(ApplicationArguments args) {
        loadLibraryFromDb();
        if (llmClient.isConfigured()) {
            worker.execute(this::seedMissingSituations);
        }
    }

    public void loadLibraryFromDb() {
        try {
            ConcurrentHashMap<String, List<String>> fresh = new ConcurrentHashMap<>();
            List<Long> invalidIds = new ArrayList<>();
            jdbc.query(
                    "SELECT id, situation, template_text FROM commentary_library",
                    rs -> {
                        long id = rs.getLong("id");
                        String situation = rs.getString("situation");
                        String text = rs.getString("template_text");
                        if (isValidLibraryTemplateForSituation(situation, text)) {
                            fresh.computeIfAbsent(situation, k -> new CopyOnWriteArrayList<>()).add(text);
                        } else {
                            invalidIds.add(id);
                        }
                    }
            );
            for (Long id : invalidIds) {
                jdbc.update("DELETE FROM commentary_library WHERE id = ?", id);
            }
            if (!invalidIds.isEmpty()) {
                log.info("Deleted {} invalid/contradictory commentary library rows on startup.", invalidIds.size());
            }
            library.clear();
            library.putAll(fresh);
            log.info("Loaded {} commentary library situations from DB.", library.size());
        } catch (Exception ex) {
            log.debug("Could not load commentary library: {}", ex.getMessage());
        }
    }

    /** Seeds only situations that currently have fewer than MIN_LINES_TO_SKIP_SEED lines. */
    public int seedMissingSituations() {
        List<String> missing = new ArrayList<>();
        for (String situation : ALL_SITUATIONS) {
            int have = library.getOrDefault(situation, List.of()).size();
            if (have < MIN_LINES_TO_SKIP_SEED) {
                missing.add(situation);
            }
        }
        if (missing.isEmpty() || !llmClient.isConfigured()) {
            return 0;
        }
        int totalInserted = 0;
        // Batch 4 situations per call so seeding all 16 takes only 4 LLM requests.
        for (int i = 0; i < missing.size(); i += 4) {
            List<String> batch = missing.subList(i, Math.min(i + 4, missing.size()));
            totalInserted += seedBatch(batch);
        }
        log.info("Seeded {} validated AI commentary library lines across {} missing situations.", totalInserted, missing.size());
        return totalInserted;
    }

    private int seedBatch(List<String> situations) {
        String system = "You write lively, concise T20 cricket commentary templates. "
                + "Return ONLY valid JSON mapping each requested situation key to an array of 10 short varied sentences. "
                + "Rules for EVERY sentence: use ONLY the placeholders {batter} and {bowler}, include NO digits or numbers "
                + "(write words like 'boundary', 'maximum', 'single', 'two', 'three' instead of digits), "
                + "no real player names, max 130 characters each.";
        String user = "Generate 10 templates for each of these situations: " + String.join(", ", situations);
        var opt = llmClient.generate("commentary", system, user, 12_000, 2200);
        if (opt.isEmpty()) {
            return 0;
        }
        int inserted = 0;
        try {
            String raw = stripFences(opt.get());
            JsonNode root = objectMapper.readTree(raw);
            for (String situation : situations) {
                JsonNode arr = root.path(situation);
                if (!arr.isArray()) {
                    continue;
                }
                for (JsonNode item : arr) {
                    if (!item.isTextual()) {
                        continue;
                    }
                    String line = item.asText().trim();
                    if (!isValidLibraryTemplateForSituation(situation, line)) {
                        continue;
                    }
                    jdbc.update(
                            "INSERT INTO commentary_library (situation, template_text, source) VALUES (?, ?, 'ai_library')",
                            situation, line
                    );
                    library.computeIfAbsent(situation, k -> new CopyOnWriteArrayList<>()).add(line);
                    inserted++;
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to parse commentary library batch: {}", ex.getMessage());
        }
        return inserted;
    }

    private static final Pattern BOUNDARY_WORD = Pattern.compile("\\b(boundary|boundaries|ropes?|fences?|into the stands|cleared)\\b");
    private static final Pattern MAXIMUM_OR_SIX_WORD = Pattern.compile("\\b(maximum|six|sixer|sixes)\\b");
    private static final Pattern GENERIC_FORBIDDEN_ON_NON_WICKET = Pattern.compile("\\b(duck|zero|nought|nil|wicket|holes? out|caught|bowled|lbw|stumped|run out|hit wicket)\\b");

    public static boolean isValidLibraryTemplateForSituation(String situation, String line) {
        if (!isValidLibraryTemplate(line)) {
            return false;
        }
        String sit = situation == null ? "" : situation.toLowerCase(Locale.ROOT);
        String lower = line.toLowerCase(Locale.ROOT);

        // Only four and six may mention boundary/rope/fence; only six may mention maximum/sixer.
        boolean isFour = "four".equals(sit);
        boolean isSix = "six".equals(sit);
        if (!isFour && !isSix && BOUNDARY_WORD.matcher(lower).find()) {
            return false;
        }
        if (!isSix && MAXIMUM_OR_SIX_WORD.matcher(lower).find()) {
            return false;
        }

        // Prevent run-count or dismissal contradictions per situation.
        if (sit.startsWith("wicket_")) {
            String wicketType = sit.substring("wicket_".length()).replace('_', ' ');
            if (Pattern.compile("\\b(duck|zero|nought|nil|fifty|hundred|century)\\b").matcher(lower).find()) {
                return false;
            }
            if (!CommentaryGuard.dismissalMatches(lower, wicketType)) {
                return false;
            }
            return true;
        }
        if (GENERIC_FORBIDDEN_ON_NON_WICKET.matcher(lower).find()) {
            return false;
        }
        return switch (sit) {
            case "dot" -> !Pattern.compile("\\b(single|double|couple|triple|one|two|three|four|runs)\\b").matcher(lower).find();
            case "one" -> !Pattern.compile("\\b(dot|double|couple|triple|two|three|four)\\b").matcher(lower).find();
            case "two" -> !Pattern.compile("\\b(dot|single|triple|one|three|four)\\b").matcher(lower).find();
            case "three" -> !Pattern.compile("\\b(dot|single|double|couple|one|two|four)\\b").matcher(lower).find();
            case "four" -> !Pattern.compile("\\b(dot|single|double|triple|one|two|three)\\b").matcher(lower).find();
            case "six" -> !Pattern.compile("\\b(dot|single|double|triple|one|two|three|four)\\b").matcher(lower).find();
            case "wide" -> !Pattern.compile("\\b(no-ball|no ball|bye|leg-bye|leg bye|single|two|three|four)\\b").matcher(lower).find();
            case "no_ball" -> !Pattern.compile("\\b(wide|bye|leg-bye|leg bye|four)\\b").matcher(lower).find();
            case "bye" -> !Pattern.compile("\\b(wide|no-ball|no ball|leg-bye|leg bye|four)\\b").matcher(lower).find();
            case "leg_bye" -> !Pattern.compile("\\b(wide|no-ball|no ball)\\b|(?<!leg[-\\s])\\bbye\\b").matcher(lower).find();
            default -> true;
        };
    }

    public static boolean isValidLibraryTemplate(String line) {
        if (line == null || line.length() < 12 || line.length() > 160) {
            return false;
        }
        if (line.contains("\n") || DIGIT_PATTERN.matcher(line).find()) {
            return false;
        }
        Matcher m = PLACEHOLDER_PATTERN.matcher(line);
        while (m.find()) {
            String name = m.group(1);
            if (!"batter".equals(name) && !"bowler".equals(name)) {
                return false;
            }
        }
        String lower = line.toLowerCase(Locale.ROOT);
        for (String p : CricketTeams.TEAM_A_PLAYERS) {
            if (lower.contains(p.toLowerCase(Locale.ROOT))) return false;
        }
        for (String p : CricketTeams.TEAM_B_PLAYERS) {
            if (lower.contains(p.toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }

    /** Fast, zero-I/O decoration called right before inserting/broadcasting each ball. */
    public BallMessage decorateBallWithLibrary(BallMessage ball) {
        String key = situationKey(ball);
        List<String> options = library.get(key);
        if (options == null || options.isEmpty()) {
            return ball;
        }
        String tpl = options.get(rng.nextInt(options.size()));
        String filled = tpl.replace("{batter}", ball.batter()).replace("{bowler}", ball.bowler());
        if (!CommentaryGuard.isSafeCommentary(filled, ball)) {
            return ball;
        }
        return new BallMessage(
                ball.type(), ball.seq(), ball.matchId(), ball.gameNo(), ball.innings(),
                ball.over(), ball.ballInOver(), ball.batter(), ball.bowler(),
                ball.runs(), ball.extras(), ball.extraType(), ball.wicket(), ball.wicketType(),
                ball.score(), filled, "ai_library", ball.ts()
        );
    }

    @Override
    public void onBallCommitted(BallMessage ball) {
        onBallCommittedWithContext(ball, null, null);
    }

    @Override
    public void onBallCommittedWithContext(BallMessage ball, Integer batterTotalRuns, Integer batterTotalBalls) {
        // Live AI upgrade ONLY for wickets and sixes when viewers are watching.
        boolean bigMoment = ball.wicket() || ball.runs() == 6;
        if (!bigMoment || hub.viewerCount(ball.matchId()) <= 0 || !llmClient.isConfigured()) {
            return;
        }
        worker.execute(() -> upgradeWithLiveAi(ball, batterTotalRuns, batterTotalBalls));
    }

    private void upgradeWithLiveAi(BallMessage ball, Integer batterTotalRuns, Integer batterTotalBalls) {
        try {
            String system = "You are a crisp T20 cricket commentator. Reply with ONE exciting sentence under 25 words. "
                    + "Use ONLY the exact player names, dismissal type, and numbers provided. "
                    + "NEVER call a batter out for zero/duck unless their final score is literally 0 runs. "
                    + "Do not invent stats.";
            String batterScorePart = (batterTotalRuns != null && batterTotalBalls != null)
                    ? String.format("final innings score: %d runs off %d balls", batterTotalRuns, batterTotalBalls)
                    : "innings score unavailable";
            String user = ball.wicket()
                    ? String.format(
                            "Batter: %s (%s), Bowler: %s, Exact dismissal: %s, Runs off this ball: %d, Team score: %d/%d (%s overs), Target: %s",
                            ball.batter(), batterScorePart, ball.bowler(), ball.wicketType(),
                            ball.runs(), ball.score().runs(), ball.score().wickets(),
                            ball.score().overs(), ball.score().target() == null ? "none" : ball.score().target()
                    )
                    : String.format(
                            "Batter: %s (%s), Bowler: %s, Event: SIX, Runs off this ball: %d, Team score: %d/%d (%s overs), Target: %s",
                            ball.batter(), batterScorePart, ball.bowler(),
                            ball.runs(), ball.score().runs(), ball.score().wickets(),
                            ball.score().overs(), ball.score().target() == null ? "none" : ball.score().target()
                    );
            var generated = llmClient.generate("commentary", system, user, 5000, 600);
            if (generated.isEmpty()) {
                return;
            }
            String line = generated.get().replaceAll("\\s+", " ").trim();
            if (!CommentaryGuard.isSafeCommentary(line, ball, batterTotalRuns, batterTotalBalls)) {
                return;
            }
            matchRepository.updateBallCommentary(ball.matchId(), ball.seq(), line, "ai_live");
            hub.broadcastEvent(ball.matchId(), Map.of(
                    "type", "commentary",
                    "matchId", ball.matchId(),
                    "ballSeq", ball.seq(),
                    "commentary", line,
                    "commentarySource", "ai_live",
                    "ts", Instant.now().toString()
            ));
        } catch (Exception ex) {
            log.debug("Live AI commentary skipped seq={}: {}", ball.seq(), ex.getMessage());
        }
    }

    public Map<String, Object> commentaryStats(String matchId) {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("ai_live", 0L);
        counts.put("ai_library", 0L);
        counts.put("template", 0L);
        jdbc.query(
                "SELECT commentary_source, COUNT(*) AS cnt FROM balls WHERE match_id = ? GROUP BY commentary_source",
                rs -> { counts.put(rs.getString("commentary_source"), rs.getLong("cnt")); },
                matchId
        );
        Map<String, Integer> libCounts = new LinkedHashMap<>();
        for (String s : ALL_SITUATIONS) {
            libCounts.put(s, library.getOrDefault(s, List.of()).size());
        }
        int totalLib = libCounts.values().stream().mapToInt(Integer::intValue).sum();
        return Map.of(
                "matchId", matchId,
                "ai_live", counts.getOrDefault("ai_live", 0L),
                "ai_library", counts.getOrDefault("ai_library", 0L),
                "template", counts.getOrDefault("template", 0L),
                "libraryLines", totalLib,
                "libraryBySituation", libCounts
        );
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

    private String stripFences(String raw) {
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceAll("^```(?:json)?\\s*", "").replaceAll("\\s*```$", "");
        }
        int firstBrace = s.indexOf('{');
        int lastBrace = s.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return s.substring(firstBrace, lastBrace + 1);
        }
        return s;
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
    }
}
