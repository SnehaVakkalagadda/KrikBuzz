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
        if (admin == null || admin.email() == null || admin.email().isBlank()
                || admin.password() == null || admin.password().isBlank()) {
            log.info("ADMIN_EMAIL/ADMIN_PASSWORD not set; skipping admin seed.");
            return;
        }
        String normalizedEmail = admin.email().trim().toLowerCase(Locale.ROOT);
        String name = (admin.name() == null || admin.name().isBlank()) ? "Krikbuzz Admin" : admin.name().trim();
        String hash = passwordEncoder.encode(admin.password());
        boolean inserted = userRepository.insertIfAbsent(normalizedEmail, hash, name, "admin");
        if (inserted) {
            log.info("Seeded admin account.");
        } else {
            log.info("Admin account already exists; leaving unchanged.");
        }
    }
}
