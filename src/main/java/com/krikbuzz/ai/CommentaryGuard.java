package com.krikbuzz.ai;

import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketTeams;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prevents AI-generated commentary from inventing numbers, contradicting
 * batter totals via number words (e.g. "duck"/"zero"), using the wrong
 * dismissal wording (e.g. "holes out" on a bowled wicket), or referencing
 * players who were not involved in the delivery.
 */
public final class CommentaryGuard {
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\b\\d+\\b");
    private static final Pattern OUT_FOR_RUNS = Pattern.compile(
            "\\b(?:out|departs?|dismissed|goes|walks?|falls?|removed|gone|bowled|caught|lbw|stumped)\\s+for\\s+(\\d+)\\b"
    );

    private static final Pattern DUCK_OR_ZERO = Pattern.compile("\\b(duck|zero|nought|nil)\\b");
    private static final Pattern FIFTY_WORDS = Pattern.compile("\\b(fifty|half-century|half century)\\b");
    private static final Pattern HUNDRED_WORDS = Pattern.compile("\\b(hundred|century|ton)\\b");

    private static final Pattern CAUGHT_WORDS = Pattern.compile("\\b(holes? out|caught|skyed|skied|snatched|safe hands|takes the catch|in the deep|edge behind|edged)\\b");
    private static final Pattern BOWLED_WORDS = Pattern.compile("\\b(clean bowled|timbers|stumps? shattered|castled|rattles? the stumps|knocks? over|clatters?)\\b");
    private static final Pattern LBW_WORDS = Pattern.compile("\\b(lbw|plumb|trapped in front|pinned in front|leg before)\\b");
    private static final Pattern RUN_OUT_WORDS = Pattern.compile("\\b(run out|direct hit|short of the crease|stranded)\\b");
    private static final Pattern STUMPED_WORDS = Pattern.compile("\\b(stumped|bails whipped|out of the crease|down the track)\\b");
    private static final Pattern HIT_WICKET_WORDS = Pattern.compile("\\b(hit wicket|treads? on|steps? back onto|knocks? own stumps)\\b");

    private CommentaryGuard() {}

    public static boolean isSafeCommentary(String candidate, BallMessage ball) {
        return isSafeCommentary(candidate, ball, null, null);
    }

    public static boolean isSafeCommentary(String candidate, BallMessage ball, Integer batterTotalRuns, Integer batterTotalBalls) {
        if (candidate == null || candidate.isBlank() || candidate.length() > 260) {
            return false;
        }
        String lower = candidate.toLowerCase(Locale.ROOT);

        // 1. Every digit token must exist in the actual ball / batter facts.
        Set<String> allowedNumbers = new HashSet<>();
        allowedNumbers.add(String.valueOf(ball.runs()));
        allowedNumbers.add(String.valueOf(ball.extras()));
        allowedNumbers.add(String.valueOf(ball.runs() + ball.extras()));
        allowedNumbers.add(String.valueOf(ball.over()));
        allowedNumbers.add(String.valueOf(ball.ballInOver()));
        allowedNumbers.add(String.valueOf(ball.score().runs()));
        allowedNumbers.add(String.valueOf(ball.score().wickets()));
        if (ball.score().target() != null) {
            allowedNumbers.add(String.valueOf(ball.score().target()));
        }
        if (batterTotalRuns != null) {
            allowedNumbers.add(String.valueOf(batterTotalRuns));
        }
        if (batterTotalBalls != null) {
            allowedNumbers.add(String.valueOf(batterTotalBalls));
        }
        for (String p : ball.score().overs().split("\\.")) {
            allowedNumbers.add(p);
        }

        Matcher m = NUMBER_PATTERN.matcher(candidate);
        while (m.find()) {
            if (!allowedNumbers.contains(m.group())) {
                return false;
            }
        }

        // 2. Number-word checks against real batter total runs.
        if (DUCK_OR_ZERO.matcher(lower).find()) {
            if (ball.wicket()) {
                if (batterTotalRuns == null || batterTotalRuns != 0) {
                    return false;
                }
            } else if (ball.runs() != 0 || ball.extras() != 0) {
                return false;
            }
        }
        if (FIFTY_WORDS.matcher(lower).find() && (batterTotalRuns == null || batterTotalRuns < 50 || batterTotalRuns >= 100)) {
            return false;
        }
        if (HUNDRED_WORDS.matcher(lower).find() && (batterTotalRuns == null || batterTotalRuns < 100)) {
            return false;
        }

        // 3. Reject conflicting run words on non-wicket deliveries.
        if (!ball.wicket()) {
            if (ball.runs() == 0 && ball.extraType() == null && matchesAny(lower, "\\b(single|double|triple|four|six|boundary|ropes?|fence|maximum)\\b")) {
                return false;
            }
            if (ball.runs() == 1 && matchesAny(lower, "\\b(dot|two|three|four|six|boundary|ropes?|fence|maximum)\\b")) {
                return false;
            }
            if (ball.runs() == 4 && matchesAny(lower, "\\b(maximum|six|sixer|dot|single|duck)\\b")) {
                return false;
            }
            if (ball.runs() == 6 && matchesAny(lower, "\\b(dot|single|four|duck)\\b")) {
                return false;
            }
        } else {
            // 4. Dismissal wording and "out/departs/dismissed for N" must match actual wicket type & final batter runs.
            if (!dismissalMatches(lower, ball.wicketType())) {
                return false;
            }
            Matcher outFor = OUT_FOR_RUNS.matcher(lower);
            while (outFor.find()) {
                int claimed = Integer.parseInt(outFor.group(1));
                if (batterTotalRuns == null || claimed != batterTotalRuns) {
                    return false;
                }
            }
        }

        // 5. Reject any squad player's full name who is neither the batter nor the bowler on this ball.
        String allowedBatter = ball.batter().toLowerCase(Locale.ROOT);
        String allowedBowler = ball.bowler().toLowerCase(Locale.ROOT);
        for (String p : CricketTeams.TEAM_A_PLAYERS) {
            String pl = p.toLowerCase(Locale.ROOT);
            if (!pl.equals(allowedBatter) && !pl.equals(allowedBowler) && lower.contains(pl)) {
                return false;
            }
        }
        for (String p : CricketTeams.TEAM_B_PLAYERS) {
            String pl = p.toLowerCase(Locale.ROOT);
            if (!pl.equals(allowedBatter) && !pl.equals(allowedBowler) && lower.contains(pl)) {
                return false;
            }
        }
        return true;
    }

    public static boolean dismissalMatches(String lower, String wicketType) {
        String type = wicketType == null ? "" : wicketType.toLowerCase(Locale.ROOT).trim();
        if (CAUGHT_WORDS.matcher(lower).find() && !"caught".equals(type)) return false;
        if (BOWLED_WORDS.matcher(lower).find() && !"bowled".equals(type)) return false;
        if (LBW_WORDS.matcher(lower).find() && !"lbw".equals(type)) return false;
        if (RUN_OUT_WORDS.matcher(lower).find() && !"run out".equals(type)) return false;
        if (STUMPED_WORDS.matcher(lower).find() && !"stumped".equals(type)) return false;
        if (HIT_WICKET_WORDS.matcher(lower).find() && !"hit wicket".equals(type)) return false;
        return true;
    }

    private static boolean matchesAny(String text, String regex) {
        return Pattern.compile(regex).matcher(text).find();
    }
}
