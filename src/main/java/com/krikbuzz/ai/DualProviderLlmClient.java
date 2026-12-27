package com.krikbuzz.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class DualProviderLlmClient implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(DualProviderLlmClient.class);

    private final AppProperties properties;
    private final AiBudgetService budgetService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public DualProviderLlmClient(
            AppProperties properties,
            AiBudgetService budgetService,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.budgetService = budgetService;
        this.objectMapper = objectMapper;
    }

    private String geminiKey() {
        return properties.ai() == null ? "" : safe(properties.ai().geminiApiKey());
    }

    private String groqKey() {
        return properties.ai() == null ? "" : safe(properties.ai().groqApiKey());
    }

    private String geminiModel() {
        String m = properties.ai() == null ? "" : safe(properties.ai().geminiModel());
        return m.isBlank() ? "gemini-3.5-flash-lite" : m;
    }

    private String groqModel() {
        String m = properties.ai() == null ? "" : safe(properties.ai().groqModel());
        return m.isBlank() ? "openai/gpt-oss-20b" : m;
    }

    @Override
    public boolean isConfigured() {
        return !geminiKey().isBlank() || !groqKey().isBlank();
    }

    @Override
    public Optional<String> generate(String feature, String systemPrompt, String userPrompt, int timeoutMs, int maxOutputTokens) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        if (!budgetService.tryConsume(feature)) {
            log.info("Daily AI budget reached for feature={}; using fallback.", feature);
            return Optional.empty();
        }

        int clampedTimeout = Math.max(500, Math.min(timeoutMs, 15_000));
        int clampedTokens = Math.max(200, Math.min(maxOutputTokens, 4096));

        if (!geminiKey().isBlank()) {
            Optional<String> primary = callGemini(systemPrompt, userPrompt, clampedTimeout, clampedTokens, true);
            if (primary.isPresent()) {
                return primary;
            }
        }
        if (!groqKey().isBlank()) {
            return callGroq(systemPrompt, userPrompt, clampedTimeout, clampedTokens);
        }
        return Optional.empty();
    }

    private Optional<String> callGemini(String systemPrompt, String userPrompt, int timeoutMs, int maxTokens, boolean includeThinking) {
        try {
            String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                    + geminiModel() + ":generateContent";
            Map<String, Object> genConfig = new HashMap<>();
            genConfig.put("temperature", 0.35);
            genConfig.put("maxOutputTokens", maxTokens);
            if (includeThinking && geminiModel().contains("3.5")) {
                // Gemini 3.5 Flash-Lite accepts thinkingLevel=MINIMAL so reasoning tokens don't eat output tokens.
                genConfig.put("thinkingConfig", Map.of("thinkingLevel", "MINIMAL"));
            }
            Map<String, Object> body = Map.of(
                    "systemInstruction", Map.of("parts", List.of(Map.of("text", systemPrompt))),
                    "contents", List.of(Map.of("parts", List.of(Map.of("text", userPrompt)))),
                    "generationConfig", genConfig
            );
            String json = objectMapper.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", geminiKey())
                    .timeout(Duration.ofMillis(timeoutMs))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 400 && includeThinking) {
                return callGemini(systemPrompt, userPrompt, timeoutMs, maxTokens, false);
            }
            if (res.statusCode() == 429) {
                log.warn("Gemini rate limited (429); falling back to Groq if configured.");
                return Optional.empty();
            }
            if (res.statusCode() >= 400) {
                log.warn("Gemini returned HTTP {}", res.statusCode());
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(res.body());
            JsonNode textNode = root.path("candidates").path(0).path("content").path("parts").path(0).path("text");
            if (textNode.isTextual() && !textNode.asText().isBlank()) {
                return Optional.of(textNode.asText().trim());
            }
            log.warn("Gemini returned empty text payload (finishReason={})",
                    root.path("candidates").path(0).path("finishReason").asText("unknown"));
        } catch (Exception ex) {
            log.warn("Gemini request failed: {}", ex.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    private Optional<String> callGroq(String systemPrompt, String userPrompt, int timeoutMs, int maxTokens) {
        try {
            // Reasoning models (e.g. openai/gpt-oss-20b) consume completion tokens while thinking;
            // allocate generous max_tokens so content is never truncated empty.
            Map<String, Object> body = Map.of(
                    "model", groqModel(),
                    "temperature", 0.35,
                    "max_tokens", Math.max(800, maxTokens),
                    "messages", List.of(
                            Map.of("role", "system", "content", systemPrompt),
                            Map.of("role", "user", "content", userPrompt)
                    )
            );
            String json = objectMapper.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.groq.com/openai/v1/chat/completions"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + groqKey())
                    .timeout(Duration.ofMillis(timeoutMs))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 400) {
                log.warn("Groq returned HTTP {}", res.statusCode());
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(res.body());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (content.isTextual() && !content.asText().isBlank()) {
                return Optional.of(content.asText().trim());
            }
            log.warn("Groq returned empty content payload.");
        } catch (Exception ex) {
            log.warn("Groq request failed: {}", ex.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    private String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
