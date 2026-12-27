package com.krikbuzz.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.match.BallEventListener;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketRules;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchService;
import com.krikbuzz.match.MatchState;
import com.krikbuzz.realtime.MatchWebSocketHub;
import com.krikbuzz.web.ApiException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates an innings summary with EXACTLY 3 validated highlights when an innings ends.
 * Uses only computed facts; rejects any AI output containing an invented number and falls
 * back to deterministic server templates.
 */
@Service
public class InningsSummaryService implements BallEventListener {
    private static final Logger log = LoggerFactory.getLogger(InningsSummaryService.class);
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");

    public record SummaryView(
            String matchId,
            int gameNo,
            int innings,
            String battingTeam,
            int runs,
            int wickets,
            String overs,
            List<String> highlights,
            String source,
            String createdAt
    ) {}

    private final LlmClient llmClient;
    private final MatchRepository matchRepository;
    private final MatchWebSocketHub hub;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ai-summary");
        t.setDaemon(true);
        return t;
    });

    public InningsSummaryService(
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
    }

    @Override
    public void onBallCommitted(BallMessage ball) {
        // Summaries run only when an innings finishes.
    }

    @Override
    public void onInningsEnded(
            String matchId, int gameNo, int innings, MatchState.InningsSnapshot snapshot, String resultText
    ) {
        if (snapshot == null) {
            return;
        }
        worker.execute(() -> createAndBroadcastSummary(matchId, gameNo, innings, snapshot, resultText));
    }

    public SummaryView createAndBroadcastSummary(
            String matchId, int gameNo, int innings, MatchState.InningsSnapshot snap, String resultText
    ) {
        List<String> highlights = buildTemplateHighlights(innings, snap, resultText);
        String source = "template";

        if (llmClient.isConfigured()) {
            Set<String> allowedNumbers = allowedNumbersFor(innings, snap);
            List<String> aiHighlights = tryGenerateAiHighlights(innings, snap, highlights, allowedNumbers);
            if (aiHighlights != null) {
                highlights = aiHighlights;
                source = "ai_live";
            }
        }

        try {
            String json = objectMapper.writeValueAsString(highlights);
            jdbc.update("""
                    INSERT INTO innings_summaries (
                        match_id, game_no, innings, batting_team, runs, wickets, overs, highlights_json, source
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (match_id, game_no, innings) DO NOTHING
                    """,
                    matchId, gameNo, innings, snap.battingTeam(), snap.runs(), snap.wickets(),
                    snap.overs(), json, source
            );
        } catch (Exception ex) {
            log.warn("Failed to persist innings summary: {}", ex.getMessage());
        }

        SummaryView view = new SummaryView(
                matchId, gameNo, innings, snap.battingTeam(), snap.runs(), snap.wickets(),
                snap.overs(), highlights, source, Instant.now().toString()
        );
        hub.broadcastEvent(matchId, Map.of(
                "type", "summary",
                "matchId", matchId,
                "summary", view,
                "ts", Instant.now().toString()
        ));
        return view;
    }

    public List<SummaryView> getLatestSummaries(String matchId) {
        if (matchRepository.findById(matchId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId);
        }
        return jdbc.query("""
                SELECT match_id, game_no, innings, batting_team, runs, wickets, overs, highlights_json, source, created_at
                FROM innings_summaries
                WHERE match_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT 6
                """,
                (rs, rowNum) -> {
                    List<String> highlights;
                    try {
                        highlights = objectMapper.readValue(rs.getString("highlights_json"), new TypeReference<>() {});
                    } catch (Exception ex) {
                        highlights = List.of();
                    }
                    return new SummaryView(
                            rs.getString("match_id"),
                            rs.getInt("game_no"),
                            rs.getInt("innings"),
                            rs.getString("batting_team"),
                            rs.getInt("runs"),
                            rs.getInt("wickets"),
                            rs.getString("overs"),
                            highlights,
                            rs.getString("source"),
                            rs.getTimestamp("created_at").toInstant().toString()
                    );
                },
                matchId
        );
    }

    public static List<String> buildTemplateHighlights(int innings, MatchState.InningsSnapshot snap, String resultText) {
        String h1 = snap.battingTeam() + " finished innings " + innings + " at " + snap.runs() + "/" + snap.wickets()
                + " in " + snap.overs() + " overs (RR " + String.format(Locale.US, "%.2f", snap.runRate()) + ").";
        var topBatter = snap.batting().stream().max(Comparator.comparingInt(b -> b.runs)).orElse(null);
        String h2 = (topBatter != null && topBatter.runs > 0)
                ? topBatter.name + " top-scored with " + topBatter.runs + " runs off " + topBatter.balls + " balls ("
                + topBatter.fours + "x4, " + topBatter.sixes + "x6)."
                : "No individual batter scored runs in this innings.";
        var topBowler = snap.bowling().stream()
                .max(Comparator.comparingInt((MatchState.BowlerStat b) -> b.wickets).thenComparingInt(b -> -b.runsConceded))
                .orElse(null);
        String h3;
        if (innings == 2 && resultText != null && !resultText.isBlank()) {
            h3 = resultText + ".";
        } else if (topBowler != null && topBowler.wickets > 0) {
            h3 = topBowler.name + " led the bowling with " + topBowler.wickets + "/" + topBowler.runsConceded
                    + " in " + CricketRules.formatOvers(topBowler.legalBalls) + " overs.";
        } else {
            h3 = "Extras totaled " + snap.extras() + " in innings " + innings + ".";
        }
        return List.of(h1, h2, h3);
    }

    private List<String> tryGenerateAiHighlights(
            int innings, MatchState.InningsSnapshot snap, List<String> facts, Set<String> allowedNumbers
    ) {
        String system = "Rewrite the 3 cricket innings facts into EXACTLY 3 crisp highlight sentences. "
                + "Return ONLY a JSON array of 3 strings. Use ONLY the numbers already present in the facts; never invent any number.";
        String user = "Innings " + innings + " facts:\n1. " + facts.get(0) + "\n2. " + facts.get(1) + "\n3. " + facts.get(2);
        var opt = llmClient.generate("summary", system, user, 6000, 800);
        if (opt.isEmpty()) {
            return null;
        }
        try {
            String raw = opt.get().replaceAll("```json|```", "").trim();
            int start = raw.indexOf('[');
            int end = raw.lastIndexOf(']');
            if (start < 0 || end <= start) {
                return null;
            }
            JsonNode arr = objectMapper.readTree(raw.substring(start, end + 1));
            if (!arr.isArray() || arr.size() != 3) {
                return null;
            }
            List<String> result = new ArrayList<>(3);
            for (JsonNode n : arr) {
                if (!n.isTextual()) return null;
                String line = n.asText().trim();
                if (line.isEmpty() || line.length() > 220 || !numbersAllowed(line, allowedNumbers)) {
                    return null;
                }
                result.add(line);
            }
            return result;
        } catch (Exception ex) {
            return null;
        }
    }

    public static boolean numbersAllowed(String text, Set<String> allowed) {
        Matcher m = NUMBER_PATTERN.matcher(text);
        while (m.find()) {
            if (!allowed.contains(m.group())) {
                return false;
            }
        }
        return true;
    }

    private Set<String> allowedNumbersFor(int innings, MatchState.InningsSnapshot snap) {
        Set<String> set = new HashSet<>();
        set.add(String.valueOf(innings));
        set.add(String.valueOf(snap.runs()));
        set.add(String.valueOf(snap.wickets()));
        set.add(String.valueOf(snap.extras()));
        set.add(snap.overs());
        set.add(String.format(Locale.US, "%.2f", snap.runRate()));
        set.add(String.valueOf(snap.runs() + 1));
        for (String p : snap.overs().split("\\.")) set.add(p);
        for (var b : snap.batting()) {
            set.add(String.valueOf(b.runs));
            set.add(String.valueOf(b.balls));
            set.add(String.valueOf(b.fours));
            set.add(String.valueOf(b.sixes));
        }
        for (var bw : snap.bowling()) {
            set.add(String.valueOf(bw.wickets));
            set.add(String.valueOf(bw.runsConceded));
            set.add(CricketRules.formatOvers(bw.legalBalls));
            for (String p : CricketRules.formatOvers(bw.legalBalls).split("\\.")) set.add(p);
        }
        return set;
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
    }
}
