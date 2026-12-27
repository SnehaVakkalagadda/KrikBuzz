package com.krikbuzz.match;

public record BallOutcome(
        int batRuns,
        int extras,
        String extraType,
        boolean legal,
        boolean wicket,
        String wicketType,
        boolean nonStrikerRunOut
) {
    public int totalRuns() {
        return batRuns + extras;
    }

    public boolean rotatesStrike() {
        if ("wide".equals(extraType)) {
            return extras % 2 == 0;
        }
        return totalRuns() % 2 == 1;
    }

    public String shortLabel() {
        if (wicket) {
            return "W";
        }
        if ("wide".equals(extraType)) {
            return extras == 1 ? "wd" : extras + "wd";
        }
        if ("no-ball".equals(extraType)) {
            return batRuns == 0 ? "nb" : batRuns + "nb";
        }
        if ("bye".equals(extraType)) {
            return extras + "b";
        }
        if ("leg-bye".equals(extraType)) {
            return extras + "lb";
        }
        return String.valueOf(batRuns);
    }
}
