package dev.randomchat.platform.auth.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * Response returned after registration, login, or current-user lookup.
 * Never contains password or other sensitive credential data.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuthResponse(
        UUID userId,
        String email,
        String username,
        String displayName,
        Instant createdAt,
        String accessToken
) {
    public AuthResponse(UUID userId, String email, String username, String displayName, Instant createdAt) {
        this(userId, email, username, displayName, createdAt, null);
    }
}
