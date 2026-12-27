package com.krikbuzz.prediction;

import com.krikbuzz.config.AuthUser;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/matches/{id}")
public class PredictionController {
    private final PredictionService predictionService;

    public PredictionController(PredictionService predictionService) {
        this.predictionService = predictionService;
    }

    @PostMapping("/predictions")
    public ResponseEntity<PredictionDtos.PredictionView> create(
            @PathVariable String id,
            @AuthenticationPrincipal AuthUser user,
            @Valid @RequestBody PredictionDtos.CreatePredictionRequest req
    ) {
        var created = predictionService.placePrediction(user.id(), id, req);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/predictions/me")
    public List<PredictionDtos.PredictionView> myPredictions(
            @PathVariable String id,
            @AuthenticationPrincipal AuthUser user
    ) {
        return predictionService.getMyPredictions(id, user.id());
    }

    @GetMapping("/leaderboard")
    public PredictionDtos.LeaderboardResponse leaderboard(@PathVariable String id) {
        return predictionService.getLeaderboard(id);
    }
}
