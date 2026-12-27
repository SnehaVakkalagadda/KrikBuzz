package com.krikbuzz.match;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/matches")
public class MatchController {
    private final MatchService matchService;

    public MatchController(MatchService matchService) {
        this.matchService = matchService;
    }

    @GetMapping
    public List<MatchDtos.MatchSummary> listMatches() {
        return matchService.listMatches();
    }

    @GetMapping("/{id}")
    public MatchDtos.MatchSummary getMatch(@PathVariable String id) {
        return matchService.getMatch(id);
    }

    @GetMapping("/{id}/scorecard")
    public MatchDtos.ScorecardResponse getScorecard(@PathVariable String id) {
        return matchService.getScorecard(id);
    }

    @GetMapping("/{id}/balls")
    public MatchDtos.BallsResponse getBalls(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") long since
    ) {
        return matchService.getBallsSince(id, since);
    }

    @PostMapping("/{id}/simulate")
    public BallMessage simulate(@PathVariable String id) {
        return matchService.bowlOneBall(id);
    }
}
