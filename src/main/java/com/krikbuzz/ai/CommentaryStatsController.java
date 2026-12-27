package com.krikbuzz.ai;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class CommentaryStatsController {
    private final CommentaryService commentaryService;

    public CommentaryStatsController(CommentaryService commentaryService) {
        this.commentaryService = commentaryService;
    }

    @GetMapping("/api/matches/{id}/commentary-stats")
    public Map<String, Object> stats(@PathVariable String id) {
        return commentaryService.commentaryStats(id);
    }
}
