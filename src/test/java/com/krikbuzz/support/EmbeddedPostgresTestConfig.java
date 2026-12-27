package com.krikbuzz.support;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.Map;

/**
 * Provides a shared embedded PostgreSQL instance for automated tests so they
 * never touch the real Supabase database.
 */
@TestConfiguration
public class EmbeddedPostgresTestConfig {
    private static volatile EmbeddedPostgres SHARED;

    private static EmbeddedPostgres startOrReuse() {
        if (SHARED == null) {
            synchronized (EmbeddedPostgresTestConfig.class) {
                if (SHARED == null) {
                    try {
                        SHARED = EmbeddedPostgres.builder().start();
                    } catch (IOException e) {
                        throw new IllegalStateException("Failed to start embedded PostgreSQL", e);
                    }
                }
            }
        }
        return SHARED;
    }

    @Bean
    @Primary
    public DataSource dataSource() {
        EmbeddedPostgres pg = startOrReuse();
        return pg.getDatabase("postgres", "postgres", Map.of("currentSchema", "test"));
    }
}
