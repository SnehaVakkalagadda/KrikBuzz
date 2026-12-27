package com.krikbuzz.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class UserRepository {
    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record StoredUser(long id, String email, String passwordHash, String name, String role) {}

    public Optional<StoredUser> findByEmail(String normalizedEmail) {
        var list = jdbc.query(
                "SELECT id, email, password_hash, name, role FROM app_users WHERE email = ?",
                (rs, rowNum) -> new StoredUser(
                        rs.getLong("id"),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        rs.getString("name"),
                        rs.getString("role")
                ),
                normalizedEmail
        );
        return list.stream().findFirst();
    }

    public StoredUser insert(String normalizedEmail, String passwordHash, String name, String role) {
        Long id = jdbc.queryForObject(
                "INSERT INTO app_users (email, password_hash, name, role) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class,
                normalizedEmail, passwordHash, name, role
        );
        return new StoredUser(id == null ? -1L : id, normalizedEmail, passwordHash, name, role);
    }

    public boolean insertIfAbsent(String normalizedEmail, String passwordHash, String name, String role) {
        int rows = jdbc.update(
                "INSERT INTO app_users (email, password_hash, name, role) VALUES (?, ?, ?, ?) ON CONFLICT (email) DO NOTHING",
                normalizedEmail, passwordHash, name, role
        );
        return rows > 0;
    }
}
