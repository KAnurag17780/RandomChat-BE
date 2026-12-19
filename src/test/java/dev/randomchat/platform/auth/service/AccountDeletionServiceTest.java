package dev.randomchat.platform.auth.service;

import dev.randomchat.platform.auth.security.JwtService;
import dev.randomchat.platform.chat.handler.WebSocketSender;
import dev.randomchat.platform.chat.matchmaking.MatchmakingEngine;
import dev.randomchat.platform.chat.protocol.ServerEvent;
import dev.randomchat.platform.chat.session.ChatSession;
import dev.randomchat.platform.chat.session.SessionRegistry;
import dev.randomchat.platform.chat.session.UserState;
import dev.randomchat.platform.common.exception.AuthenticationFailedException;
import dev.randomchat.platform.conversation.service.ConversationService;
import dev.randomchat.platform.user.entity.AccountStatus;
import dev.randomchat.platform.user.entity.UserEntity;
import dev.randomchat.platform.user.entity.UserProfileEntity;
import dev.randomchat.platform.user.repository.UserBlockRepository;
import dev.randomchat.platform.user.repository.UserProfileRepository;
import dev.randomchat.platform.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("unit")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AccountDeletionServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private UserProfileRepository profileRepository;
    @Mock private AuthenticationManager authenticationManager;
    @Mock private UserBlockRepository blockRepository;
    @Mock private ConversationService conversationService;
    @Mock private WebSocketSender webSocketSender;

    private PasswordEncoder passwordEncoder;
    private SessionRegistry sessionRegistry;
    private MatchmakingEngine matchmakingEngine;
    private AccountDeletionService accountDeletionService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder(4);
        JwtService jwtService = new JwtService("test-jwt-secret-key-must-be-at-least-32-bytes-long!", 900_000L);
        AuthService authService = new AuthService(
                userRepository,
                profileRepository,
                passwordEncoder,
                authenticationManager,
                new HttpSessionSecurityContextRepository(),
                jwtService
        );
        sessionRegistry = new SessionRegistry();
        matchmakingEngine = new MatchmakingEngine(sessionRegistry, blockRepository);
        when(blockRepository.existsByBlockerIdAndBlockedUserId(any(), any())).thenReturn(false);

        accountDeletionService = new AccountDeletionService(
                authService,
                sessionRegistry,
                matchmakingEngine,
                conversationService,
                webSocketSender,
                false
        );
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void deleteCurrentAccount_wrongPassword_throwsAndLeavesEverythingIntact() throws Exception {
        UUID aliceId = UUID.randomUUID();
        UserEntity alice = new UserEntity(aliceId, "alice@example.com", passwordEncoder.encode("CorrectPass1!"));
        when(userRepository.findById(aliceId)).thenReturn(Optional.of(alice));

        WebSocketSession rawAliceWs = mockWs("ws-alice");
        ChatSession aliceChat = new ChatSession(rawAliceWs, aliceId, 10_000, 524_288);
        sessionRegistry.register(aliceChat);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(aliceId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession httpSession = new MockHttpSession();
        request.setSession(httpSession);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> accountDeletionService.deleteCurrentAccount("WrongPass!", request, response))
                .isInstanceOf(AuthenticationFailedException.class)
                .hasMessage("Invalid password");

        assertThat(alice.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(alice.getDeletedAt()).isNull();
        assertThat(alice.getTokenVersion()).isEqualTo(0L);
        verify(userRepository, never()).save(any());
        verify(rawAliceWs, never()).close(any());
        assertThat(httpSession.isInvalid()).isFalse();
    }

    @Test
    void deleteCurrentAccount_validPassword_softDeletesCleansWebSocketNotifiesPartnerAndInvalidatesSession() throws Exception {
        UUID aliceId = UUID.randomUUID();
        UUID bobId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();

        UserEntity alice = new UserEntity(aliceId, "alice@example.com", passwordEncoder.encode("CorrectPass1!"));
        alice.setTokenVersion(0L);
        UserProfileEntity aliceProfile = new UserProfileEntity(UUID.randomUUID(), aliceId, "alice");
        aliceProfile.setDisplayName("Alice");
        aliceProfile.setBio("Hello!");
        aliceProfile.setAvatarUrl("https://example.com/a.png");
        aliceProfile.setInterests("[\"music\"]");

        when(userRepository.findById(aliceId)).thenReturn(Optional.of(alice));
        when(profileRepository.findByUserId(aliceId)).thenReturn(Optional.of(aliceProfile));

        WebSocketSession rawBobWs = mockWs("ws-bob");
        WebSocketSession rawAliceWs = mockWs("ws-alice");
        ChatSession bobChat = new ChatSession(rawBobWs, bobId, 10_000, 524_288);
        ChatSession aliceChat = new ChatSession(rawAliceWs, aliceId, 10_000, 524_288);
        sessionRegistry.register(bobChat);
        sessionRegistry.register(aliceChat);

        // Pair Bob and Alice
        matchmakingEngine.findMatch(bobChat, UUID.randomUUID());
        MatchmakingEngine.MatchResult match = matchmakingEngine.findMatch(aliceChat, conversationId);
        assertThat(match.matched()).isTrue();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(aliceId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession httpSession = new MockHttpSession();
        request.setSession(httpSession);
        MockHttpServletResponse response = new MockHttpServletResponse();

        accountDeletionService.deleteCurrentAccount("CorrectPass1!", request, response);

        // 1. User soft-deleted and tokenVersion incremented
        assertThat(alice.getStatus()).isEqualTo(AccountStatus.DELETED);
        assertThat(alice.getDeletedAt()).isNotNull();
        assertThat(alice.getTokenVersion()).isEqualTo(1L);
        verify(userRepository).save(alice);

        // 2. Profile sanitized
        assertThat(aliceProfile.getDisplayName()).isEqualTo("Deleted User");
        assertThat(aliceProfile.getBio()).isNull();
        assertThat(aliceProfile.getAvatarUrl()).isNull();
        assertThat(aliceProfile.getInterests()).isNull();

        // 3. Active pair ended, conversation closed, partner notified
        verify(conversationService).endConversation(conversationId, "DISCONNECT");
        ArgumentCaptor<ServerEvent> eventCaptor = ArgumentCaptor.forClass(ServerEvent.class);
        verify(webSocketSender).sendEvent(eq(bobChat), eventCaptor.capture());
        assertThat(eventCaptor.getValue().getType()).isEqualTo(ServerEvent.PARTNER_LEFT);
        assertThat(eventCaptor.getValue().getReason()).isEqualTo("DISCONNECT");
        assertThat(bobChat.getState()).isEqualTo(UserState.CONNECTED);

        // 4. Alice's WebSocket closed & removed from registry
        verify(rawAliceWs).close(any(CloseStatus.class));
        assertThat(sessionRegistry.findById("ws-alice")).isEmpty();
        assertThat(matchmakingEngine.getActivePairCount()).isEqualTo(0);

        // 5. HTTP session invalidated, SecurityContext cleared, RCPSESSION expired
        assertThat(httpSession.isInvalid()).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        String setCookie = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).contains("RCPSESSION=").contains("Max-Age=0");
    }

    private WebSocketSession mockWs(String id) {
        WebSocketSession ws = mock(WebSocketSession.class);
        when(ws.getId()).thenReturn(id);
        when(ws.isOpen()).thenReturn(true);
        return ws;
    }
}
