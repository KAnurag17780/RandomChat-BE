package dev.randomchat.platform.auth.security;

import dev.randomchat.platform.user.entity.UserEntity;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class JwtServiceTest {

    private static final String SECRET = "test-jwt-secret-key-must-be-at-least-32-bytes-long!";
    private static final long EXPIRATION_MS = 900_000L;

    private JwtService jwtService;
    private SecretKey signingKey;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService(SECRET, EXPIRATION_MS);
        signingKey = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void generateAndValidate_includesTokenVersion() {
        UUID userId = UUID.randomUUID();
        UserEntity user = new UserEntity(userId, "alice@example.com", "hash");
        user.setTokenVersion(3L);

        String token = jwtService.generateAccessToken(user);
        Optional<JwtService.JwtPrincipal> parsed = jwtService.parseAndValidate(token);

        assertThat(parsed).isPresent();
        assertThat(parsed.get().userId()).isEqualTo(userId);
        assertThat(parsed.get().tokenVersion()).isEqualTo(3L);
    }

    @Test
    void parseAndValidate_rejectsMissingTokenVersionClaim() {
        UUID userId = UUID.randomUUID();
        String legacyTokenWithoutVersion = Jwts.builder()
                .subject(userId.toString())
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(Instant.now().plusMillis(60_000)))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();

        assertThat(jwtService.parseAndValidate(legacyTokenWithoutVersion)).isEmpty();
    }

    @Test
    void parseAndValidate_rejectsMalformedTokenVersionClaims() {
        UUID userId = UUID.randomUUID();

        String stringVersion = buildTokenWithRawVersion(userId, "0");
        String floatVersion = buildTokenWithRawVersion(userId, 1.5);
        String negativeVersion = buildTokenWithRawVersion(userId, -1);
        String booleanVersion = buildTokenWithRawVersion(userId, true);

        assertThat(jwtService.parseAndValidate(stringVersion)).isEmpty();
        assertThat(jwtService.parseAndValidate(floatVersion)).isEmpty();
        assertThat(jwtService.parseAndValidate(negativeVersion)).isEmpty();
        assertThat(jwtService.parseAndValidate(booleanVersion)).isEmpty();
    }

    @Test
    void parseAndValidate_rejectsExpiredOrTamperedToken() {
        UUID userId = UUID.randomUUID();
        UserEntity user = new UserEntity(userId, "alice@example.com", "hash");
        String validToken = jwtService.generateAccessToken(user);

        // Tamper payload/signature
        String tampered = validToken.substring(0, validToken.length() - 4) + "xxxx";
        assertThat(jwtService.parseAndValidate(tampered)).isEmpty();

        // Expired token
        String expired = Jwts.builder()
                .subject(userId.toString())
                .claim(JwtService.TOKEN_VERSION_CLAIM, 0L)
                .issuedAt(Date.from(Instant.now().minusSeconds(120)))
                .expiration(Date.from(Instant.now().minusSeconds(10)))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
        assertThat(jwtService.parseAndValidate(expired)).isEmpty();
    }

    @Test
    void parseAndValidate_rejectsInvalidSubjectUuid() {
        String badSub = Jwts.builder()
                .subject("not-a-uuid")
                .claim(JwtService.TOKEN_VERSION_CLAIM, 0L)
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(Instant.now().plusMillis(60_000)))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();

        assertThat(jwtService.parseAndValidate(badSub)).isEmpty();
    }

    private String buildTokenWithRawVersion(UUID userId, Object rawVersion) {
        return Jwts.builder()
                .subject(userId.toString())
                .claim(JwtService.TOKEN_VERSION_CLAIM, rawVersion)
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(Instant.now().plusMillis(60_000)))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }
}
