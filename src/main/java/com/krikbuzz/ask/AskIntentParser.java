package com.krikbuzz.ask;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps user questions to a fixed allowlist of intents using fast local rules first.
 * Uses strict word boundaries so words like "between", "better", or "drain" are never
 * mistakenly rejected as "bet" or "rain".
 */
public final class AskIntentParser {
    public static final Set<String> ALLOWED_INTENTS = Set.of(
            "score", "run_rate", "required_rate", "target", "top_scorer", "top_wicket_taker",
            "most_sixes", "most_fours", "player_sixes", "player_fours",
            "player_batting", "player_bowling", "boundaries", "extras", "last_n_balls",
            "over_summary", "best_over", "partnership", "fall_of_wickets", "innings_comparison",
            "out_of_scope"
    );

    public record ParsedIntent(String intent, String player, Integer over, Integer n) {}

    private static final Pattern LAST_N = Pattern.compile("\\blast\\s+(\\d{1,2})\\s+balls?\\b");
    private static final Pattern OVER_NO = Pattern.compile("\\bover\\s+(\\d{1,2})\\b");
    private static final Pattern OUT_OF_SCOPE = Pattern.compile(
            "\\b(weather|rain|forecast|odds|bet|betting|kohli|dhoni|rohit|bumrah|sachin|ipl)\\b"
                    + "|\\bwho will win\\b|\\bpredict\\s+(?:the\\s+)?winner\\b|\\bworld cup\\b"
                    + "|\\bignore previous\\b|\\bsystem prompt\\b|\\bdrop table\\b|select\\s+\\*|\\bsql\\b"
    );

    private AskIntentParser() {}

    public static ParsedIntent matchLocally(String question) {
        if (question == null || question.isBlank()) {
            return new ParsedIntent("out_of_scope", null, null, null);
        }
        String q = question.toLowerCase(Locale.ROOT).trim();

        if (OUT_OF_SCOPE.matcher(q).find()) {
            return new ParsedIntent("out_of_scope", null, null, null);
        }
        if ((q.contains("who") || q.contains("most") || q.contains("highest")) && q.contains("six")) {
            return new ParsedIntent("most_sixes", null, null, null);
        }
        if ((q.contains("who") || q.contains("most") || q.contains("highest")) && q.contains("four")) {
            return new ParsedIntent("most_fours", null, null, null);
        }
        if (q.contains("required") && q.contains("rate") || q.contains("rrr") || q.contains("runs needed")) {
            return new ParsedIntent("required_rate", null, null, null);
        }
        if (q.contains("run rate") || q.contains("crr")) {
            return new ParsedIntent("run_rate", null, null, null);
        }
        if (q.contains("target") || q.contains("chasing")) {
            return new ParsedIntent("target", null, null, null);
        }
        if (q.contains("top scorer") || q.contains("most runs") || q.contains("highest scorer") || q.contains("leading run")) {
            return new ParsedIntent("top_scorer", null, null, null);
        }
        if (q.contains("top wicket") || q.contains("most wicket") || q.contains("best bowler") || q.contains("leading wicket")) {
            return new ParsedIntent("top_wicket_taker", null, null, null);
        }
        if (q.contains("six") || q.contains("four") || q.contains("boundar")) {
            return new ParsedIntent("boundaries", null, null, null);
        }
        if (q.contains("extra") || q.contains("wide") || q.contains("no-ball") || q.contains("bye")) {
            return new ParsedIntent("extras", null, null, null);
        }
        if (q.contains("best over") || q.contains("highest over") || q.contains("most expensive over")) {
            return new ParsedIntent("best_over", null, null, null);
        }
        if (q.contains("partnership")) {
            return new ParsedIntent("partnership", null, null, null);
        }
        if (q.contains("fall of wicket") || q.contains("fow") || q.contains("wickets fall")) {
            return new ParsedIntent("fall_of_wickets", null, null, null);
        }
        if (q.contains("compare") && q.contains("innings") || q.contains("innings comparison")) {
            return new ParsedIntent("innings_comparison", null, null, null);
        }
        Matcher lastMatcher = LAST_N.matcher(q);
        if (lastMatcher.find()) {
            int n = Math.max(1, Math.min(12, Integer.parseInt(lastMatcher.group(1))));
            return new ParsedIntent("last_n_balls", null, null, n);
        }
        Matcher overMatcher = OVER_NO.matcher(q);
        if (overMatcher.find()) {
            int ov = Math.max(1, Math.min(20, Integer.parseInt(overMatcher.group(1))));
            return new ParsedIntent("over_summary", null, ov, null);
        }
        if (q.contains("score") || q.contains("what's the match") || q.contains("current score") || q.contains("status")) {
            return new ParsedIntent("score", null, null, null);
        }
        return null;
    }
}
