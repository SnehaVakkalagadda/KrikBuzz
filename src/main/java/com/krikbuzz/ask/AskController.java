package com.krikbuzz.ask;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/matches/{id}/ask")
public class AskController {
    private final AskMatchService askMatchService;

    public AskController(AskMatchService askMatchService) {
        this.askMatchService = askMatchService;
    }

    public record AskRequest(
            @NotBlank(message = "question is required")
            @Size(min = 1, max = 300, message = "question must be 1 to 300 characters")
            String question
    ) {}

    @PostMapping
    public Map<String, String> ask(@PathVariable String id, @Valid @RequestBody AskRequest req) {
        return Map.of("answer", askMatchService.answer(id, req.question()));
    }
}
