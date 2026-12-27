package com.krikbuzz.ai;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class InningsSummaryController {
    private final InningsSummaryService summaryService;

    public InningsSummaryController(InningsSummaryService summaryService) {
        this.summaryService = summaryService;
    }

    @GetMapping("/api/matches/{id}/summary")
    public Map<String, Object> summaries(@PathVariable String id) {
        return Map.of("matchId", id, "summaries", summaryService.getLatestSummaries(id));
    }
}
