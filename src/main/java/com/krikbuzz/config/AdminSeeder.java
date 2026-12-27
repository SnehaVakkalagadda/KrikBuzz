package com.krikbuzz.config;

import com.krikbuzz.auth.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Component
public class AdminSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AdminSeeder.class);

    private final AppProperties properties;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public AdminSeeder(AppProperties properties, UserRepository userRepository, PasswordEncoder passwordEncoder) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        AppProperties.Admin admin = properties.admin();
        if (admin != null) {
            seedAccount(admin.email(), admin.password(), admin.name(), "admin", "Admin", "Krikbuzz Admin");
        }
        AppProperties.DemoAccount demoAdmin = properties.demoAdmin();
        if (demoAdmin != null) {
            seedAccount(demoAdmin.email(), demoAdmin.password(), demoAdmin.name(), "admin", "Demo admin", "Demo Admin");
        }
        AppProperties.DemoAccount demoFan = properties.demoFan();
        if (demoFan != null) {
            seedAccount(demoFan.email(), demoFan.password(), demoFan.name(), "fan", "Demo fan", "Demo Fan");
        }
    }

    /** Seeds an account idempotently with BCrypt; skips if blank and never logs emails or passwords. */
    public boolean seedAccount(
            String email, String password, String name, String role, String label, String defaultName
    ) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            log.info("{} credentials not set; skipping seed.", label);
            return false;
        }
        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        String finalName = (name == null || name.isBlank()) ? defaultName : name.trim();
        String hash = passwordEncoder.encode(password);
        boolean inserted = userRepository.insertIfAbsent(normalizedEmail, hash, finalName, role);
        if (inserted) {
            log.info("Seeded {} account.", label);
        } else {
            log.info("{} account already exists; leaving unchanged.", label);
        }
        return inserted;
    }
}
