package com.krikbuzz.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.ai.LlmClient;
import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketRules;
import com.krikbuzz.match.CricketSimulatorEngine;
import com.krikbuzz.match.CricketTeams;
import com.krikbuzz.match.MatchRepository;
import com.krikbuzz.match.MatchState;
import com.krikbuzz.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Answers match questions without ever letting the LLM invent a number or write SQL:
 *   1. Strict word-boundary out-of-scope check first.
 *   2. Check for a squad player name (full name or unambiguous first name) BEFORE general rules.
 *   3. Check for unknown named player (e.g. "how many sixes did John Doe hit?") and refuse politely.
 *   4. Match general local intent rules (e.g. "who hit the most sixes?" names the player).
 *   5. Optional LLM fallback classifies ONLY into the fixed intent allowlist JSON.
 *   6. Java executes fixed parameterized queries/state lookups and formats with server templates.
 */
@Service
public class AskMatchService {
    private static final Pattern DID_PLAYER_PATTERN = Pattern.compile(
            "\\bdid\\s+([a-z]+(?:\\s+[a-z]+)?)\\s+(?:hit|score|take|bowl|make|get|concede)\\b"
    );
    private static final Pattern STATS_FOR_PATTERN = Pattern.compile(
            "\\b(?:for|of)\\s+([A-Z][a-z]+(?:\\s+[A-Z][a-z]+)?)"
    );
    private static final List<String> ALL_SQUAD_PLAYERS;
    private static final Map<String, String> UNIQUE_FIRST_NAMES = new HashMap<>();

    static {
        List<String> all = new ArrayList<>();
        all.addAll(CricketTeams.TEAM_A_PLAYERS);
        all.addAll(CricketTeams.TEAM_B_PLAYERS);
        ALL_SQUAD_PLAYERS = List.copyOf(all);

        Map<String, List<String>> byFirst = new HashMap<>();
        for (String full : ALL_SQUAD_PLAYERS) {
            String first = full.split(" ")[0].toLowerCase(Locale.ROOT);
            byFirst.computeIfAbsent(first, k -> new ArrayList<>()).add(full);
        }
        for (var e : byFirst.entrySet()) {
            if (e.getValue().size() == 1) {
                UNIQUE_FIRST_NAMES.put(e.getKey(), e.getValue().get(0));
            }
        }
    }

    private final MatchRepository matchRepository;
    private final JdbcTemplate jdbc;
    private final LlmClient llmClient;
    private final ObjectMapper objectMapper;

    public AskMatchService(
            MatchRepository matchRepository,
            JdbcTemplate jdbc,
            LlmClient llmClient,
            ObjectMapper objectMapper
    ) {
        this.matchRepository = matchRepository;
        this.jdbc = jdbc;
        this.llmClient = llmClient;
        this.objectMapper = objectMapper;
    }

    public String answer(String matchId, String question) {
        CricketSimulatorEngine.MatchRow row = matchRepository.findById(matchId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "match_not_found", "Unknown match: " + matchId));

        if (question == null || question.isBlank()) {
            return outOfScopeMessage();
        }
        String lower = question.toLowerCase(Locale.ROOT).trim();

        // 1. Word-boundary out-of-scope check FIRST (rejects "bet"/"rain" as whole words, never "better"/"between").
        AskIntentParser.ParsedIntent quick = AskIntentParser.matchLocally(question);
        if (quick != null && "out_of_scope".equals(quick.intent())) {
            return outOfScopeMessage();
        }

        // 2. Player-specific check BEFORE general rules so "How many sixes did Kabir Deshmukh hit?"
        //    always returns that player's stat instead of the team total.
        String matchedPlayer = findMentionedPlayer(lower);
        if (matchedPlayer != null) {
            if (lower.contains("six")) {
                return executeIntent(row, new AskIntentParser.ParsedIntent("player_sixes", matchedPlayer, null, null));
            }
            if (lower.contains("four")) {
                return executeIntent(row, new AskIntentParser.ParsedIntent("player_fours", matchedPlayer, null, null));
            }
            boolean bowlingAsk = lower.matches(".*\\b(bowl|bowling|wicket|wickets|econ|economy|conced|conceded)\\b.*");
            return executeIntent(row, new AskIntentParser.ParsedIntent(
                    bowlingAsk ? "player_bowling" : "player_batting", matchedPlayer, null, null));
        }

        // 3. Team & generic-group checks BEFORE unknown-player detection.
        String teamName = findMentionedTeam(lower, row);
        if (teamName != null && (lower.contains("run") || lower.contains("score") || lower.contains("make") || lower.contains("total"))) {
            return answerTeamRuns(row, teamName);
        }
        if (Pattern.compile("\\b(the bowlers|bowlers)\\b").matcher(lower).find() && lower.contains("wicket")) {
            return "The bowlers have taken " + row.wickets() + " wicket(s) in the current innings ("
                    + row.bowlingTeam() + " bowling against " + row.battingTeam() + ").";
        }

        // 4. Refuse politely if the user asks about a named person NOT in either squad.
        String unknownName = detectUnknownPlayerName(question, lower);
        if (unknownName != null) {
            return "I couldn't find " + unknownName + " in this match between "
                    + row.teamA() + " and " + row.teamB() + ".";
        }

        // 4. General local intent rules (includes "who hit the most sixes?" -> names player).
        if (quick != null) {
            return executeIntent(row, quick);
        }

        // 5. Optional LLM classification fallback strictly against the allowlist.
        AskIntentParser.ParsedIntent classified = classifyWithLlm(question);
        return executeIntent(row, classified);
    }

    private String findMentionedPlayer(String lowerQuestion) {
        // Full names first (exact match anywhere with word boundaries).
        for (String full : ALL_SQUAD_PLAYERS) {
            Pattern p = Pattern.compile("\\b" + Pattern.quote(full.toLowerCase(Locale.ROOT)) + "\\b");
            if (p.matcher(lowerQuestion).find()) {
                return full;
            }
        }
        // Unambiguous first names next.
        for (var e : UNIQUE_FIRST_NAMES.entrySet()) {
            Pattern p = Pattern.compile("\\b" + Pattern.quote(e.getKey()) + "\\b");
            if (p.matcher(lowerQuestion).find()) {
                return e.getValue();
            }
        }
        return null;
    }

    private String findMentionedTeam(String lowerQuestion, CricketSimulatorEngine.MatchRow row) {
        if (Pattern.compile("\\b(deccan hawks|deccan|hawks)\\b").matcher(lowerQuestion).find()) {
            return CricketTeams.TEAM_A;
        }
        if (Pattern.compile("\\b(coastal sharks|coastal|sharks)\\b").matcher(lowerQuestion).find()) {
            return CricketTeams.TEAM_B;
        }
        return null;
    }

    private String answerTeamRuns(CricketSimulatorEngine.MatchRow row, String teamName) {
        if (teamName.equals(row.battingTeam())) {
            return teamName + " have scored " + row.runs() + "/" + row.wickets()
                    + " in " + CricketRules.formatOvers(row.legalBalls()) + " overs (Game #" + row.gameNo() + ").";
        }
        MatchState.InningsSnapshot i1 = row.state().innings1;
        if (i1 != null && teamName.equals(i1.battingTeam())) {
            return teamName + " scored " + i1.runs() + "/" + i1.wickets()
                    + " in " + i1.overs() + " overs in innings 1 (Game #" + row.gameNo() + ").";
        }
        return teamName + " have not batted yet in game #" + row.gameNo() + ".";
    }

    private String detectUnknownPlayerName(String originalQuestion, String lower) {
        Matcher m1 = DID_PLAYER_PATTERN.matcher(lower);
        if (m1.find()) {
            String candidate = m1.group(1).trim();
            if (!Set.of("he", "she", "they", "it", "the team", "the batter", "the bowler", "the bowlers", "bowlers", "batters", "anyone", "someone").contains(candidate)) {
                return candidate;
            }
        }
        Matcher m2 = STATS_FOR_PATTERN.matcher(originalQuestion);
        if (m2.find()) {
            String candidate = m2.group(1).trim();
            String cl = candidate.toLowerCase(Locale.ROOT);
            if (!Set.of("deccan", "deccan hawks", "coastal", "coastal sharks", "innings", "over", "match", "this", "today").contains(cl)) {
                return candidate;
            }
        }
        return null;
    }

    private AskIntentParser.ParsedIntent classifyWithLlm(String question) {
        if (!llmClient.isConfigured()) {
            return new AskIntentParser.ParsedIntent("out_of_scope", null, null, null);
        }
        String system = "Classify the cricket match question inside <q> tags into ONE allowlisted intent JSON. "
                + "Allowed intents: score, run_rate, required_rate, target, top_scorer, top_wicket_taker, "
                + "most_sixes, most_fours, player_sixes, player_fours, player_batting, player_bowling, "
                + "boundaries, extras, last_n_balls, over_summary, best_over, partnership, fall_of_wickets, "
                + "innings_comparison, out_of_scope. "
                + "Reply ONLY with JSON: {\"intent\":\"...\",\"player\":null,\"over\":null,\"n\":null}.";
        var opt = llmClient.generate("ask", system, "<q>" + question.replace("</q>", "") + "</q>", 3500, 300);
        if (opt.isEmpty()) {
            return new AskIntentParser.ParsedIntent("out_of_scope", null, null, null);
        }
        try {
            String raw = opt.get().replaceAll("```json|```", "").trim();
            JsonNode n = objectMapper.readTree(raw);
            String intentName = n.path("intent").asText("out_of_scope");
            if (!AskIntentParser.ALLOWED_INTENTS.contains(intentName)) {
                intentName = "out_of_scope";
            }
            String player = n.path("player").isTextual() ? n.get("player").asText() : null;
            Integer over = n.path("over").isInt() ? Math.max(1, Math.min(20, n.get("over").asInt())) : null;
            Integer count = n.path("n").isInt() ? Math.max(1, Math.min(12, n.get("n").asInt())) : null;
            return new AskIntentParser.ParsedIntent(intentName, player, over, count);
        } catch (Exception ex) {
            return new AskIntentParser.ParsedIntent("out_of_scope", null, null, null);
        }
    }

    private String executeIntent(CricketSimulatorEngine.MatchRow row, AskIntentParser.ParsedIntent intent) {
        MatchState state = row.state();
        String overs = CricketRules.formatOvers(row.legalBalls());
        double crr = CricketRules.calculateRunRate(row.runs(), row.legalBalls());

        return switch (intent.intent()) {
            case "score" -> row.battingTeam() + " are " + row.runs() + "/" + row.wickets()
                    + " in " + overs + " overs (Game #" + row.gameNo() + ", Innings " + row.innings() + ")"
                    + (row.target() != null ? ", chasing " + row.target() + "." : ".");
            case "run_rate" -> "Current run rate for " + row.battingTeam() + " is " + String.format(Locale.US, "%.2f", crr)
                    + " (" + row.runs() + " runs in " + overs + " overs).";
            case "required_rate" -> {
                if (row.innings() != 2 || row.target() == null) {
                    yield "Required run rate applies in innings 2. Right now innings 1 is in progress.";
                }
                int needed = Math.max(0, row.target() - row.runs());
                int ballsLeft = Math.max(0, CricketRules.MAX_LEGAL_BALLS - row.legalBalls());
                double rrr = ballsLeft == 0 ? 0.0 : (needed * 6.0) / ballsLeft;
                yield row.battingTeam() + " need " + needed + " runs from " + ballsLeft
                        + " balls (RRR " + String.format(Locale.US, "%.2f", rrr) + ").";
            }
            case "target" -> row.target() == null
                    ? "No target set yet — " + row.battingTeam() + " are batting first on " + row.runs() + "/" + row.wickets() + "."
                    : "The target is " + row.target() + ". " + row.battingTeam() + " have " + row.runs() + "/" + row.wickets() + ".";
            case "top_scorer" -> {
                var top = state.batters.values().stream().max(Comparator.comparingInt(b -> b.runs));
                if (top.isEmpty() || top.get().runs == 0) {
                    yield "No batter has scored runs yet in this innings.";
                }
                var b = top.get();
                yield "Top scorer in the current innings is " + b.name + " with " + b.runs
                        + " runs off " + b.balls + " balls (" + b.fours + "x4, " + b.sixes + "x6).";
            }
            case "most_sixes" -> {
                var top = allBattersAcrossGame(state).stream().max(Comparator.comparingInt(b -> b.sixes));
                if (top.isEmpty() || top.get().sixes == 0) {
                    yield "No sixes have been hit yet in this game.";
                }
                var b = top.get();
                yield b.name + " has hit the most sixes in this game with " + b.sixes + " six(es).";
            }
            case "most_fours" -> {
                var top = allBattersAcrossGame(state).stream().max(Comparator.comparingInt(b -> b.fours));
                if (top.isEmpty() || top.get().fours == 0) {
                    yield "No fours have been hit yet in this game.";
                }
                var b = top.get();
                yield b.name + " has hit the most fours in this game with " + b.fours + " four(s).";
            }
            case "player_sixes" -> {
                MatchState.BatterStat b = findBatterAcrossGame(state, intent.player());
                if (b == null) {
                    yield intent.player() + " has not batted yet in this game.";
                }
                yield b.name + " has hit " + b.sixes + " six(es) off " + b.balls + " ball(s).";
            }
            case "player_fours" -> {
                MatchState.BatterStat b = findBatterAcrossGame(state, intent.player());
                if (b == null) {
                    yield intent.player() + " has not batted yet in this game.";
                }
                yield b.name + " has hit " + b.fours + " four(s) off " + b.balls + " ball(s).";
            }
            case "top_wicket_taker" -> {
                var top = state.bowlers.values().stream()
                        .max(Comparator.comparingInt((MatchState.BowlerStat bw) -> bw.wickets)
                                .thenComparingInt(bw -> -bw.runsConceded));
                if (top.isEmpty() || top.get().wickets == 0) {
                    yield "No wickets have fallen yet in this innings.";
                }
                var bw = top.get();
                yield "Top wicket-taker in the current innings is " + bw.name + " with "
                        + bw.wickets + "/" + bw.runsConceded + " in " + CricketRules.formatOvers(bw.legalBalls) + " overs.";
            }
            case "player_batting" -> {
                String name = intent.player() == null ? row.striker() : intent.player();
                MatchState.BatterStat b = findBatterAcrossGame(state, name);
                if (b == null) {
                    yield "I could not find batting stats for " + name + " in this game.";
                }
                yield b.name + " has scored " + b.runs + " runs off " + b.balls + " balls ("
                        + b.fours + " fours, " + b.sixes + " sixes)" + (b.out ? " — " + b.dismissal + "." : " — not out.");
            }
            case "player_bowling" -> {
                String name = intent.player() == null ? row.currentBowler() : intent.player();
                MatchState.BowlerStat bw = findBowlerAcrossGame(state, name);
                if (bw == null) {
                    yield "I could not find bowling figures for " + name + " in this game.";
                }
                yield bw.name + " has figures of " + bw.wickets + "/" + bw.runsConceded
                        + " in " + CricketRules.formatOvers(bw.legalBalls) + " overs.";
            }
            case "boundaries" -> {
                int fours = state.batters.values().stream().mapToInt(b -> b.fours).sum();
                int sixes = state.batters.values().stream().mapToInt(b -> b.sixes).sum();
                yield "In the current innings, " + row.battingTeam() + " have hit " + fours + " fours and " + sixes + " sixes.";
            }
            case "extras" -> "Total extras conceded in the current innings: " + state.extrasTotal + ".";
            case "partnership" -> "The current partnership is " + state.partnershipRuns
                    + " runs off " + state.partnershipBalls + " balls (" + row.striker() + " & " + row.nonStriker() + ").";
            case "fall_of_wickets" -> {
                if (state.fallOfWickets.isEmpty()) {
                    yield "No wickets have fallen yet in this innings.";
                }
                String list = state.fallOfWickets.stream()
                        .map(f -> f.wicketNo() + "-" + f.runs() + " (" + f.batter() + ", " + f.overs() + ")")
                        .collect(Collectors.joining(", "));
                yield "Fall of wickets: " + list + ".";
            }
            case "last_n_balls" -> {
                int n = intent.n() == null ? 6 : intent.n();
                List<BallMessage> recent = matchRepository.findRecentBalls(row.id(), n);
                if (recent.isEmpty()) {
                    yield "No balls have been bowled yet.";
                }
                String summary = recent.stream()
                        .map(b -> (b.over() - 1) + "." + b.ballInOver() + " " + (b.wicket() ? "W" : (b.runs() + b.extras()) + "r"))
                        .collect(Collectors.joining(", "));
                yield "Last " + recent.size() + " balls: " + summary + ".";
            }
            case "over_summary" -> {
                int ov = intent.over() == null ? CricketRules.currentOverNumber(row.legalBalls()) : intent.over();
                var stats = jdbc.queryForMap("""
                        SELECT COUNT(*) AS cnt,
                               COALESCE(SUM(runs + extras), 0) AS total_runs,
                               COUNT(*) FILTER (WHERE wicket = TRUE) AS wkts
                        FROM balls
                        WHERE match_id = ? AND game_no = ? AND innings = ? AND over_no = ?
                        """, row.id(), row.gameNo(), row.innings(), ov);
                long cnt = ((Number) stats.get("cnt")).longValue();
                if (cnt == 0) {
                    yield "Over " + ov + " of innings " + row.innings() + " has not been bowled yet.";
                }
                yield "In over " + ov + " (innings " + row.innings() + "), "
                        + stats.get("total_runs") + " runs were scored and " + stats.get("wkts")
                        + " wicket(s) fell across " + cnt + " deliveries.";
            }
            case "best_over" -> {
                var best = jdbc.query("""
                        SELECT over_no, COALESCE(SUM(runs + extras), 0) AS total_runs
                        FROM balls
                        WHERE match_id = ? AND game_no = ? AND innings = ?
                        GROUP BY over_no
                        ORDER BY total_runs DESC, over_no ASC
                        LIMIT 1
                        """,
                        (rs, r) -> new int[]{rs.getInt("over_no"), rs.getInt("total_runs")},
                        row.id(), row.gameNo(), row.innings()
                );
                if (best.isEmpty()) {
                    yield "No overs have been bowled yet in this innings.";
                }
                yield "Highest-scoring over in this innings is over " + best.get(0)[0]
                        + " with " + best.get(0)[1] + " runs.";
            }
            case "innings_comparison" -> {
                if (state.innings1 == null) {
                    yield "Innings 1 is still in progress: " + row.battingTeam() + " are "
                            + row.runs() + "/" + row.wickets() + " (" + overs + ").";
                }
                var i1 = state.innings1;
                yield "Innings 1: " + i1.battingTeam() + " " + i1.runs() + "/" + i1.wickets() + " (" + i1.overs() + ", RR " + i1.runRate() + "). "
                        + "Innings 2: " + row.battingTeam() + " " + row.runs() + "/" + row.wickets() + " (" + overs + ", RR " + crr + ").";
            }
            default -> outOfScopeMessage();
        };
    }

    private String outOfScopeMessage() {
        return "I can only answer questions using live data from this match (score, run rate, target, top scorer, bowlers, boundaries, extras, last balls, overs, partnerships, fall of wickets, and innings comparison).";
    }

    private List<MatchState.BatterStat> allBattersAcrossGame(MatchState state) {
        List<MatchState.BatterStat> list = new ArrayList<>(state.batters.values());
        if (state.innings1 != null && state.innings1.batting() != null) {
            list.addAll(state.innings1.batting());
        }
        return list;
    }

    private MatchState.BatterStat findBatterAcrossGame(MatchState state, String name) {
        if (name == null) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        for (var e : state.batters.entrySet()) {
            if (e.getKey().toLowerCase(Locale.ROOT).equals(lower)) return e.getValue();
        }
        if (state.innings1 != null && state.innings1.batting() != null) {
            for (var b : state.innings1.batting()) {
                if (b.name.toLowerCase(Locale.ROOT).equals(lower)) return b;
            }
        }
        return null;
    }

    private MatchState.BowlerStat findBowlerAcrossGame(MatchState state, String name) {
        if (name == null) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        for (var e : state.bowlers.entrySet()) {
            if (e.getKey().toLowerCase(Locale.ROOT).equals(lower)) return e.getValue();
        }
        if (state.innings1 != null && state.innings1.bowling() != null) {
            for (var bw : state.innings1.bowling()) {
                if (bw.name.toLowerCase(Locale.ROOT).equals(lower)) return bw;
            }
        }
        return null;
    }
}
