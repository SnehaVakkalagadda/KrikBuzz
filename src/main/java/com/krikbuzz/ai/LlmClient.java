package com.krikbuzz.ai;

import java.util.Optional;

/**
 * Single abstraction over Gemini (primary) and Groq (fallback).
 * Implementations return Optional.empty() when unconfigured, over budget, or timed out.
 */
public interface LlmClient {
    boolean isConfigured();

    Optional<String> generate(String feature, String systemPrompt, String userPrompt, int timeoutMs);
}
