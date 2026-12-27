package com.krikbuzz.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthDtos {
    private AuthDtos() {}

    // Intentionally omits any `role` field so client-supplied roles are ignored and signup always creates a fan.
    public record SignupRequest(
            @NotBlank(message = "email is required")
            @Email(message = "must be a valid email")
            @Size(max = 255)
            String email,

            @NotBlank(message = "password is required")
            @Size(min = 6, max = 128, message = "password must be 6 to 128 characters")
            String password,

            @NotBlank(message = "name is required")
            @Size(min = 1, max = 120, message = "name must be 1 to 120 characters")
            String name
    ) {}

    public record LoginRequest(
            @NotBlank(message = "email is required")
            @Email(message = "must be a valid email")
            String email,

            @NotBlank(message = "password is required")
            String password
    ) {}

    public record UserView(long id, String email, String name, String role) {}

    public record AuthResponse(String token, UserView user) {}
}
