package dev.randomchat.platform.auth.security;

import dev.randomchat.platform.user.entity.AccountStatus;
import dev.randomchat.platform.user.entity.UserEntity;
import dev.randomchat.platform.user.repository.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Authenticates JWT Bearer tokens and validates both JWTs and stateful HTTP sessions
 * against the user's current {@link AccountStatus} and {@code tokenVersion} in PostgreSQL.
 * <p>
 * Security invariants:
 * <ul>
 *   <li>If a {@code Bearer} token (or {@code /ws/chat?token=...}) is present, it is the sole
 *       credential evaluated — an invalid/outdated JWT clears any cookie-loaded context rather
 *       than silently falling back to an HTTP session.</li>
 *   <li>Tokens belonging to {@code DELETED}, {@code SUSPENDED}, or {@code DISABLED} users are rejected.</li>
 *   <li>Tokens with an outdated, missing, or malformed {@code tokenVersion} are rejected.</li>
 *   <li>Existing {@code RCPSESSION} HTTP sessions are likewise verified against {@code tokenVersion}
 *       and account status so multi-tab sessions are immediately invalidated on account deletion.</li>
 * </ul>
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    public static final String SESSION_TOKEN_VERSION_ATTR = "TOKEN_VERSION";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final UserRepository userRepository;

    public JwtAuthenticationFilter(JwtService jwtService, UserRepository userRepository) {
        this.jwtService = jwtService;
        this.userRepository = userRepository;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain)
            throws ServletException, IOException {

        String token = extractJwtFromRequest(request);
        if (token != null) {
            authenticateWithJwt(token, request);
            filterChain.doFilter(request, response);
            return;
        }

        validateExistingSessionAuthentication(request);
        filterChain.doFilter(request, response);
    }

    private String extractJwtFromRequest(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return authHeader.substring(BEARER_PREFIX.length()).trim();
        }
        // Support browser WebSocket upgrade requests that cannot attach custom Authorization headers
        if ("/ws/chat".equals(request.getRequestURI())) {
            String queryToken = request.getParameter("token");
            if (queryToken != null && !queryToken.isBlank()) {
                return queryToken.trim();
            }
        }
        return null;
    }

    private void authenticateWithJwt(String token, HttpServletRequest request) {
        Optional<JwtService.JwtPrincipal> parsedOpt = jwtService.parseAndValidate(token);
        if (parsedOpt.isEmpty()) {
            // Do not fall back to any pre-existing HttpSession context when an explicit Bearer token is invalid
            SecurityContextHolder.clearContext();
            return;
        }

        JwtService.JwtPrincipal principal = parsedOpt.get();
        UserEntity user = userRepository.findById(principal.userId()).orElse(null);

        if (!isActiveUserWithMatchingVersion(user, principal.tokenVersion())) {
            log.debug("Rejected JWT for userId={} (inactive or tokenVersion mismatch)", principal.userId());
            SecurityContextHolder.clearContext();
            return;
        }

        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                user.getId().toString(),
                null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
    }

    private void validateExistingSessionAuthentication(HttpServletRequest request) {
        Authentication existingAuth = SecurityContextHolder.getContext().getAuthentication();
        if (existingAuth == null
                || !existingAuth.isAuthenticated()
                || existingAuth instanceof AnonymousAuthenticationToken) {
            return;
        }

        UUID userId;
        try {
            userId = UUID.fromString(existingAuth.getName());
        } catch (IllegalArgumentException e) {
            return;
        }

        UserEntity user = userRepository.findById(userId).orElse(null);
        HttpSession session = request.getSession(false);

        if (user == null || user.getStatus() != AccountStatus.ACTIVE || user.getDeletedAt() != null) {
            invalidateSessionAndContext(session);
            return;
        }

        if (session != null) {
            Object sessionVersion = session.getAttribute(SESSION_TOKEN_VERSION_ATTR);
            if (!(sessionVersion instanceof Long ver) || ver != user.getTokenVersion()) {
                log.debug("Invalidated session for userId={} due to missing or outdated TOKEN_VERSION", userId);
                invalidateSessionAndContext(session);
            }
        }
    }

    private boolean isActiveUserWithMatchingVersion(UserEntity user, long tokenVersion) {
        return user != null
                && user.getStatus() == AccountStatus.ACTIVE
                && user.getDeletedAt() == null
                && user.getTokenVersion() == tokenVersion;
    }

    private void invalidateSessionAndContext(HttpSession session) {
        SecurityContextHolder.clearContext();
        if (session != null) {
            try {
                session.invalidate();
            } catch (IllegalStateException ignored) {
                // Already invalidated
            }
        }
    }
}
