package com.krikbuzz.ai;

import com.krikbuzz.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class AiBudgetService {
    private final JdbcTemplate jdbc;
    private final AppProperties properties;

    public AiBudgetService(JdbcTemplate jdbc, AppProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    public int limitFor(String feature) {
        AppProperties.Ai.Budget b = properties.ai() != null ? properties.ai().budget() : null;
        if (b == null) {
            return 50;
        }
        return switch (feature) {
            case "chat" -> b.chat();
            case "ask" -> b.ask();
            case "commentary" -> b.commentary();
            case "summary" -> b.summary();
            default -> 25;
        };
    }

    /** Atomically increments daily usage only if below the configured cap. */
    public boolean tryConsume(String feature) {
        int limit = limitFor(feature);
        if (limit <= 0) {
            return false;
        }
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        var updated = jdbc.query("""
                INSERT INTO ai_usage_daily (usage_date, feature, request_count)
                VALUES (?, ?, 1)
                ON CONFLICT (usage_date, feature) DO UPDATE
                SET request_count = ai_usage_daily.request_count + 1
                WHERE ai_usage_daily.request_count < ?
                RETURNING request_count
                """,
                (rs, rowNum) -> rs.getInt(1),
                Date.valueOf(today), feature, limit
        );
        return !updated.isEmpty();
    }

    public Map<String, Object> usageSnapshot() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Map<String, Integer> used = new LinkedHashMap<>();
        jdbc.query(
                "SELECT feature, request_count FROM ai_usage_daily WHERE usage_date = ?",
                rs -> {
                    used.put(rs.getString("feature"), rs.getInt("request_count"));
                },
                Date.valueOf(today)
        );
        Map<String, Object> result = new LinkedHashMap<>();
        for (String f : new String[]{"chat", "ask", "commentary", "summary"}) {
            result.put(f, Map.of("used", used.getOrDefault(f, 0), "limit", limitFor(f)));
        }
        return result;
    }
}
