package dev.randomchat.platform.auth.security;

import dev.randomchat.platform.user.entity.AccountStatus;
import dev.randomchat.platform.user.entity.UserEntity;
import dev.randomchat.platform.user.repository.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("unit")
@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    private static final String SECRET = "test-jwt-secret-key-must-be-at-least-32-bytes-long!";

    @Mock
    private UserRepository userRepository;

    private JwtService jwtService;
    private JwtAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService(SECRET, 900_000L);
        filter = new JwtAuthenticationFilter(jwtService, userRepository);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void validJwt_activeUserAndMatchingVersion_setsAuthentication() throws Exception {
        UUID userId = UUID.randomUUID();
        UserEntity user = activeUser(userId, 2L);
        String token = jwtService.generateAccessToken(user);

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/me");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo(userId.toString());
    }

    @Test
    void outdatedTokenVersion_rejectedAndClearsPreloadedContext() throws Exception {
        UUID userId = UUID.randomUUID();
        UserEntity oldUserSnapshot = activeUser(userId, 0L);
        String oldToken = jwtService.generateAccessToken(oldUserSnapshot);

        // User's DB version was incremented (e.g., on delete/revoke)
        UserEntity currentDbUser = activeUser(userId, 1L);
        when(userRepository.findById(userId)).thenReturn(Optional.of(currentDbUser));

        // Even if a cookie had pre-loaded a SecurityContext, invalid Bearer token must clear it
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/me");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + oldToken);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, mock(FilterChain.class));

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void deletedOrSuspendedUser_rejectedEvenIfTokenVersionMatches() throws Exception {
        UUID deletedId = UUID.randomUUID();
        UserEntity deletedUser = activeUser(deletedId, 1L);
        String deletedUserToken = jwtService.generateAccessToken(deletedUser);
        deletedUser.setStatus(AccountStatus.DELETED);
        deletedUser.setDeletedAt(Instant.now());

        when(userRepository.findById(deletedId)).thenReturn(Optional.of(deletedUser));

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/auth/me");
        req1.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + deletedUserToken);
        filter.doFilter(req1, new MockHttpServletResponse(), mock(FilterChain.class));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        UUID suspendedId = UUID.randomUUID();
        UserEntity suspendedUser = activeUser(suspendedId, 0L);
        String suspendedToken = jwtService.generateAccessToken(suspendedUser);
        suspendedUser.setStatus(AccountStatus.SUSPENDED);

        when(userRepository.findById(suspendedId)).thenReturn(Optional.of(suspendedUser));

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/auth/me");
        req2.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + suspendedToken);
        filter.doFilter(req2, new MockHttpServletResponse(), mock(FilterChain.class));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void legacyJwtWithoutVersionClaim_cannotBypassValidation() throws Exception {
        UUID userId = UUID.randomUUID();
        SecretKey key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
        String legacyToken = Jwts.builder()
                .subject(userId.toString())
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(Instant.now().plusMillis(60_000)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/auth/me");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + legacyToken);
        filter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void cookieSession_withOutdatedOrMissingTokenVersion_invalidatesSession() throws Exception {
        UUID userId = UUID.randomUUID();
        UserEntity user = activeUser(userId, 1L);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        // 1. Outdated session version (e.g. another tab deleted or bumped version)
        MockHttpSession staleSession = new MockHttpSession();
        staleSession.setAttribute(JwtAuthenticationFilter.SESSION_TOKEN_VERSION_ATTR, 0L);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/auth/me");
        req1.setSession(staleSession);
        filter.doFilter(req1, new MockHttpServletResponse(), mock(FilterChain.class));

        assertThat(staleSession.isInvalid()).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // 2. Missing TOKEN_VERSION attribute (pre-implementation session)
        MockHttpSession legacySession = new MockHttpSession();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/auth/me");
        req2.setSession(legacySession);
        filter.doFilter(req2, new MockHttpServletResponse(), mock(FilterChain.class));

        assertThat(legacySession.isInvalid()).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private UserEntity activeUser(UUID id, long tokenVersion) {
        UserEntity user = new UserEntity(id, "user@example.com", "hash");
        user.setStatus(AccountStatus.ACTIVE);
        user.setTokenVersion(tokenVersion);
        return user;
    }
}
