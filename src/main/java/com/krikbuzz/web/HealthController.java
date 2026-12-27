package com.krikbuzz.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class HealthController {
    // Spring MVC automatically handles HEAD requests for @GetMapping endpoints.
    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @GetMapping("/api/time")
    public Map<String, Long> time() {
        return Map.of("epochMs", System.currentTimeMillis());
    }
}
