package com.krikbuzz.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import java.util.Map;

@Configuration
public class SecurityConfig {
    private final JwtAuthFilter jwtAuthFilter;
    private final ObjectMapper objectMapper;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter, ObjectMapper objectMapper) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.objectMapper = objectMapper;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) ->
                                writeJsonError(res, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized", "Authentication required"))
                        .accessDeniedHandler((req, res, ex) ->
                                writeJsonError(res, HttpServletResponse.SC_FORBIDDEN, "forbidden", "Admin role required"))
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/api/health", "/api/time").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/health", "/api/time").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/signup", "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches", "/api/matches/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/*/balls", "/api/matches/*/leaderboard", "/api/matches/*/chat").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/matches/*/scorecard", "/api/matches/*/summary").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/matches/*/simulate").hasRole("ADMIN")
                        .requestMatchers("/api/matches/*/predictions", "/api/matches/*/chat", "/api/matches/*/ask").authenticated()
                        .requestMatchers("/api/**").authenticated()
                        .requestMatchers("/ws", "/ws/**").permitAll()
                        // Static SPA assets & routes served by Spring Boot
                        .anyRequest().permitAll()
                )
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    private void writeJsonError(HttpServletResponse response, int status, String error, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), Map.of("error", error, "message", message));
    }
}
