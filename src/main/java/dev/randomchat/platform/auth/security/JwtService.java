package dev.randomchat.platform.auth.security;

import dev.randomchat.platform.user.entity.UserEntity;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues and validates signed HS256 JWT access tokens with embedded {@code tokenVersion} claims.
 * <p>
 * Security guarantees:
 * <ul>
 *   <li>Tokens without an explicit integer {@code tokenVersion} claim are rejected (prevents legacy/missing-claim bypass).</li>
 *   <li>Malformed, non-numeric, floating-point, or negative {@code tokenVersion} values are rejected.</li>
 *   <li>Signature, expiration, and UUID subject format are strictly verified.</li>
 * </ul>
 */
@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    public static final String TOKEN_VERSION_CLAIM = "tokenVersion";

    private final SecretKey signingKey;
    private final long expirationMs;

    public JwtService(
            @Value("${app.jwt.secret}") String secret,
            @Value("${app.jwt.expiration-ms:900000}") long expirationMs) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("app.jwt.secret must be at least 32 bytes for HS256");
        }
        if (expirationMs <= 0) {
            throw new IllegalArgumentException("app.jwt.expiration-ms must be positive");
        }
        this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = expirationMs;
    }

    /**
     * Generates a signed JWT access token embedding the user's ID and current {@code tokenVersion}.
     */
    public String generateAccessToken(UserEntity user) {
        Instant now = Instant.now();
        Instant expiry = now.plusMillis(expirationMs);

        return Jwts.builder()
                .subject(user.getId().toString())
                .claim(TOKEN_VERSION_CLAIM, user.getTokenVersion())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * Parses, verifies signature/expiration, and extracts subject + {@code tokenVersion}.
     * Returns {@link Optional#empty()} if the token is invalid, expired, missing required claims,
     * or has a malformed {@code tokenVersion}.
     */
    public Optional<JwtPrincipal> parseAndValidate(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }

        Claims claims;
        try {
            claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        } catch (JwtException | IllegalArgumentException e) {
            log.debug("JWT verification failed: {}", e.getMessage());
            return Optional.empty();
        }

        String subject = claims.getSubject();
        if (subject == null || subject.isBlank()) {
            return Optional.empty();
        }

        UUID userId;
        try {
            userId = UUID.fromString(subject);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }

        // Strict claim extraction: missing or non-integer claims MUST NOT default to 0.
        Object rawVersion = claims.get(TOKEN_VERSION_CLAIM);
        long tokenVersion;
        if (rawVersion instanceof Integer i) {
            tokenVersion = i.longValue();
        } else if (rawVersion instanceof Long l) {
            tokenVersion = l;
        } else {
            log.debug("Rejected JWT with missing or malformed {} claim: {}", TOKEN_VERSION_CLAIM, rawVersion);
            return Optional.empty();
        }

        if (tokenVersion < 0) {
            return Optional.empty();
        }

        return Optional.of(new JwtPrincipal(userId, tokenVersion));
    }

    public record JwtPrincipal(UUID userId, long tokenVersion) {}
}
