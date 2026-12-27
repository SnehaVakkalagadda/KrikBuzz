package com.krikbuzz.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String dbSchema,
        Jwt jwt,
        Admin admin,
        DemoAccount demoFan,
        DemoAccount demoAdmin,
        Simulator simulator,
        Ai ai
) {
    public record Jwt(String secret, long expiryMinutes) {}
    public record Admin(String email, String password, String name) {}
    public record DemoAccount(String email, String password, String name) {}
    public record Simulator(boolean enabled, long intervalMs, int leaseSeconds, int retentionHours) {}
    public record Ai(String geminiApiKey, String geminiModel, String groqApiKey, String groqModel, Budget budget) {
        public record Budget(int chat, int ask, int commentary, int summary) {}
    }
}
