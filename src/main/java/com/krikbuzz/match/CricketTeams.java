package com.krikbuzz.match;

import java.util.List;

public final class CricketTeams {
    private CricketTeams() {}

    public static final String TEAM_A = "Deccan Hawks";
    public static final String TEAM_B = "Coastal Sharks";

    // Indices 0-4 are specialist batters/keeper, index 5 is an all-rounder, indices 6-10 are bowlers (6 total).
    public static final List<String> TEAM_A_PLAYERS = List.of(
            "Aarav Nair",
            "Rohan Kulkarni",
            "Vihaan Rao",
            "Kabir Deshmukh",
            "Siddharth Menon",
            "Pranav Joshi",
            "Ishaan Verma",
            "Karthik Reddy",
            "Nikhil Gowda",
            "Arjun Bhat",
            "Tanmay Shetty"
    );

    public static final List<String> TEAM_B_PLAYERS = List.of(
            "Devansh Pillai",
            "Reyansh Iyer",
            "Aditya Saxena",
            "Kunal Kapoor",
            "Harshvardhan Gill",
            "Ritvik Sharma",
            "Yashwant Patel",
            "Manav Choudhary",
            "Samarth Tiwari",
            "Varun Malhotra",
            "Dhruv Bansal"
    );

    public static List<String> squadFor(String teamName) {
        if (TEAM_A.equals(teamName)) {
            return TEAM_A_PLAYERS;
        }
        return TEAM_B_PLAYERS;
    }

    public static List<String> bowlersFor(String teamName) {
        List<String> squad = squadFor(teamName);
        return squad.subList(5, squad.size());
    }
}
