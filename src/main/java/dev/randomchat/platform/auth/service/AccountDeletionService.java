package dev.randomchat.platform.auth.service;

import dev.randomchat.platform.chat.handler.WebSocketSender;
import dev.randomchat.platform.chat.matchmaking.MatchmakingEngine;
import dev.randomchat.platform.chat.protocol.ServerEvent;
import dev.randomchat.platform.chat.session.ChatSession;
import dev.randomchat.platform.chat.session.SessionRegistry;
import dev.randomchat.platform.conversation.service.ConversationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.CloseStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates account soft-deletion across persistence, active WebSocket sessions,
 * matchmaking pairs, and HTTP session/cookie cleanup.
 * <p>
 * Runs database mutation inside {@link AuthService#softDeleteCurrentUser(String)} first
 * so the {@code DELETED} status and incremented {@code tokenVersion} are committed
 * before tearing down active WebSocket and HTTP sessions.
 */
@Service
public class AccountDeletionService {

    private static final Logger log = LoggerFactory.getLogger(AccountDeletionService.class);
    private static final CloseStatus ACCOUNT_DELETED_CLOSE_STATUS =
            new CloseStatus(CloseStatus.POLICY_VIOLATION.getCode(), "Account deleted");

    private final AuthService authService;
    private final SessionRegistry sessionRegistry;
    private final MatchmakingEngine matchmakingEngine;
    private final ConversationService conversationService;
    private final WebSocketSender webSocketSender;
    private final boolean sessionCookieSecure;

    public AccountDeletionService(
            AuthService authService,
            SessionRegistry sessionRegistry,
            MatchmakingEngine matchmakingEngine,
            ConversationService conversationService,
            WebSocketSender webSocketSender,
            @Value("${server.servlet.session.cookie.secure:false}") boolean sessionCookieSecure) {
        this.authService = authService;
        this.sessionRegistry = sessionRegistry;
        this.matchmakingEngine = matchmakingEngine;
        this.conversationService = conversationService;
        this.webSocketSender = webSocketSender;
        this.sessionCookieSecure = sessionCookieSecure;
    }

    /**
     * Soft-deletes the authenticated user's account, terminates all active WebSocket
     * connections and matchmaking pairs, and invalidates the HTTP session and cookie.
     */
    public void deleteCurrentAccount(String password,
                                     HttpServletRequest httpRequest,
                                     HttpServletResponse httpResponse) {
        // 1. Verify password and commit soft-delete + tokenVersion increment in DB
        UUID userId = authService.softDeleteCurrentUser(password);

        // 2. Disconnect all active WebSocket sessions for this user and notify any partners
        disconnectActiveWebSockets(userId);

        // 3. Invalidate HTTP session and clear RCPSESSION cookie
        invalidateHttpSession(httpRequest, httpResponse);
    }

    private void disconnectActiveWebSockets(UUID userId) {
        List<ChatSession> userSessions = sessionRegistry.allSessions().stream()
                .filter(s -> userId.equals(s.getUserId()))
                .toList();

        for (ChatSession session : userSessions) {
            try {
                Optional<MatchmakingEngine.LeaveResult> leaveResult =
                        matchmakingEngine.leaveOrDisconnect(session);

                leaveResult.ifPresent(result -> {
                    if (result.endedPair() != null) {
                        conversationService.endConversation(
                                result.endedPair().getConversationId(), "DISCONNECT");
                    }
                    if (result.partner() != null) {
                        webSocketSender.sendEvent(result.partner(), ServerEvent.partnerLeft("DISCONNECT"));
                    }
                });

                matchmakingEngine.finalizeDisconnect(session);

                if (session.isOpen()) {
                    session.getDecoratedSession().close(ACCOUNT_DELETED_CLOSE_STATUS);
                }
            } catch (Exception e) {
                log.warn("Error cleaning up WebSocket session {} for deleted user {}: {}",
                        session.getSessionId(), userId, e.getMessage());
            }
        }
    }

    private void invalidateHttpSession(HttpServletRequest request, HttpServletResponse response) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (request != null && response != null) {
            new SecurityContextLogoutHandler().logout(request, response, auth);
            ResponseCookie expiredCookie = ResponseCookie.from("RCPSESSION", "")
                    .httpOnly(true)
                    .secure(sessionCookieSecure)
                    .sameSite("Lax")
                    .path("/")
                    .maxAge(0)
                    .build();
            response.addHeader(HttpHeaders.SET_COOKIE, expiredCookie.toString());
        } else {
            SecurityContextHolder.clearContext();
        }
    }
}
