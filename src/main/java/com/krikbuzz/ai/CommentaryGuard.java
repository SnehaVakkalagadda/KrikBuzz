package com.krikbuzz.ai;

import com.krikbuzz.match.BallMessage;
import com.krikbuzz.match.CricketTeams;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prevents AI-generated commentary from inventing numbers or referencing players
 * who were not involved in the delivery.
 */
public final class CommentaryGuard {
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\b\\d+\\b");

    private CommentaryGuard() {}

    public static boolean isSafeCommentary(String candidate, BallMessage ball) {
        if (candidate == null || candidate.isBlank() || candidate.length() > 260) {
            return false;
        }
        // Every number appearing in the commentary must exist in the actual ball facts.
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
        String[] overParts = ball.score().overs().split("\\.");
        for (String p : overParts) {
            allowedNumbers.add(p);
        }

        Matcher m = NUMBER_PATTERN.matcher(candidate);
        while (m.find()) {
            if (!allowedNumbers.contains(m.group())) {
                return false;
            }
        }

        // Reject any squad player's full name who is neither the batter nor the bowler on this ball.
        String lower = candidate.toLowerCase(Locale.ROOT);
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
}
