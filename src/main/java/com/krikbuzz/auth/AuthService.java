package com.krikbuzz.auth;

import com.krikbuzz.config.AuthUser;
import com.krikbuzz.config.JwtService;
import com.krikbuzz.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
public class AuthService {
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public AuthDtos.AuthResponse signup(AuthDtos.SignupRequest req) {
        String email = normalizeEmail(req.email());
        String name = req.name().trim();
        if (name.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_input", "name is required");
        }
        String hash = passwordEncoder.encode(req.password());
        UserRepository.StoredUser created;
        try {
            // Hardcoded "fan": never trust any role value from the signup request.
            created = userRepository.insert(email, hash, name, "fan");
        } catch (DuplicateKeyException ex) {
            throw new ApiException(HttpStatus.CONFLICT, "duplicate_email", "An account with this email already exists");
        }
        return toResponse(created);
    }

    public AuthDtos.AuthResponse login(AuthDtos.LoginRequest req) {
        String email = normalizeEmail(req.email());
        UserRepository.StoredUser user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Invalid email or password"));
        if (!passwordEncoder.matches(req.password(), user.passwordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Invalid email or password");
        }
        return toResponse(user);
    }

    private AuthDtos.AuthResponse toResponse(UserRepository.StoredUser user) {
        AuthUser authUser = new AuthUser(user.id(), user.email(), user.name(), user.role());
        String token = jwtService.issueToken(authUser);
        AuthDtos.UserView view = new AuthDtos.UserView(user.id(), user.email(), user.name(), user.role());
        return new AuthDtos.AuthResponse(token, view);
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
