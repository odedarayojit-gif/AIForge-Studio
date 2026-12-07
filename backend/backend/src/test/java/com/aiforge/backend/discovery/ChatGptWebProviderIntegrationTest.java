package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * Isolated tests for Step 48B ChatGPT Web Provider Integration
 * using AuthenticatedBrowserBridgeAdapter and in-memory mocked persistence.
 */
@ExtendWith(MockitoExtension.class)
class ChatGptWebProviderIntegrationTest {

    @Mock
    private DiscoveredProviderRepository providerRepo;

    @Mock
    private UserProviderConnectionRepository connectionRepo;

    private DynamicCapabilityRegistry registry;
    private UniversalDiscoveryEngine engine;
    private CapabilityRouterService router;
    private User userA;
    private User userB;

    @BeforeEach
    void setUp() {
        Map<String, DiscoveredProvider> dbProviders = new ConcurrentHashMap<>();
        Map<String, UserProviderConnection> dbConnections = new ConcurrentHashMap<>();

        userA = new User();
        userA.setId(201L);
        userA.setEmail("usera@aiforge.test");

        userB = new User();
        userB.setId(202L);
        userB.setEmail("userb@aiforge.test");

        lenient().when(providerRepo.save(any(DiscoveredProvider.class))).thenAnswer(inv -> {
            DiscoveredProvider p = inv.getArgument(0);
            dbProviders.put(p.getProviderId(), p);
            return p;
        });
        lenient().when(providerRepo.findById(any(String.class))).thenAnswer(inv ->
                Optional.ofNullable(dbProviders.get(inv.getArgument(0))));
        lenient().when(providerRepo.findAll()).thenAnswer(inv -> new ArrayList<>(dbProviders.values()));

        lenient().when(connectionRepo.save(any(UserProviderConnection.class))).thenAnswer(inv -> {
            UserProviderConnection c = inv.getArgument(0);
            dbConnections.put(c.getUser().getId() + ":" + c.getProviderId(), c);
            return c;
        });
        lenient().when(connectionRepo.findByUser_IdAndProviderId(any(Long.class), any(String.class))).thenAnswer(inv ->
                Optional.ofNullable(dbConnections.get(inv.getArgument(0) + ":" + inv.getArgument(1))));

        registry = new DynamicCapabilityRegistry(providerRepo, connectionRepo);
        engine = new UniversalDiscoveryEngine(registry);
        router = new CapabilityRouterService(registry);
    }

    @Test
    void registersChatGptWebVerifiesDomainResolvesTabAndEnforcesPerUserIsolation() {
        assertTrue(UniversalDiscoveryEngine.isSafeOfficialUrl("https://chatgpt.com/"));
        assertFalse(UniversalDiscoveryEngine.isSafeOfficialUrl("http://chatgpt.com/"));
        assertFalse(UniversalDiscoveryEngine.isSafeOfficialUrl("https://localhost/chatgpt"));

        // Credential leak in discovery metadata is rejected (no credential persistence)
        Map<String, Object> unsafe = engine.discoverCandidate(
                "chatgpt-web", "ChatGPT sk-1234567890abcdef123456", "OpenAI", "https://chatgpt.com/",
                "ai_provider", Set.of("research_assistance"),
                List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", "free/plus"
        );
        assertEquals(false, unsafe.get("ok"));

        Map<String, Object> disc = engine.discoverCandidate(
                "chatgpt-web",
                "ChatGPT Web",
                "OpenAI",
                "https://chatgpt.com/",
                List.of("https://chatgpt.com/"),
                "official_website",
                "ai_provider",
                Set.of("research_assistance", "reasoning_assistance", "coding_assistance", "read_only_doc_analysis"),
                List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI),
                "browser_session",
                "web_session",
                false
        );
        assertEquals(true, disc.get("ok"));

        Map<String, Object> eval = engine.evaluateCandidate("chatgpt-web", true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
        assertEquals(true, eval.get("ok"));
        assertEquals("supported", eval.get("status"));

        // UserA connects; UserB remains disconnected (cross-user isolation)
        assertEquals(true, engine.authorizeConnection(userA, "chatgpt-web").get("ok"));
        assertEquals("CONNECTED", registry.getUserConnection(userA.getId(), "chatgpt-web").orElseThrow().getConnectionStatus());
        assertTrue(registry.getUserConnection(userB.getId(), "chatgpt-web").isEmpty());

        router.registerAdapter(AuthenticatedBrowserBridgeAdapter.ADAPTER_ID, new AuthenticatedBrowserBridgeAdapter(payload -> {
            String op = String.valueOf(payload.get("operation"));
            return switch (op) {
                case "LIST_TABS" -> Map.of(
                        "ok", true,
                        "tabs", List.of(Map.of("tabId", 99123, "url", "https://chatgpt.com/c/abc"))
                );
                case "DISCOVER_UI" -> Map.of(
                        "ok", true,
                        "elements", List.of(
                                Map.of("category", "button", "label", "New chat", "disabled", false),
                                Map.of("category", "composer", "role", "textbox", "label", "Ask ChatGPT", "disabled", false)
                        )
                );
                case "READ_PAGE_CONTENT" -> Map.of("ok", true, "content", "ChatGPT workspace ready");
                default -> Map.of("ok", false);
            };
        }));

        // UserA routes verified capability successfully
        Map<String, Object> routeA = router.routeAndExecuteForUser(userA, "research_assistance", "Verify readiness");
        assertEquals(true, routeA.get("ok"));
        assertEquals("chatgpt-web", routeA.get("provider_id"));

        // UserB is blocked (not connected)
        Map<String, Object> routeB = router.routeAndExecuteForUser(userB, "research_assistance", "Verify readiness");
        assertEquals(false, routeB.get("ok"));
        assertEquals("not_connected_or_unsupported", routeB.get("status"));

        // Unsupported capability rejected
        Map<String, Object> unsupported = router.routeAndExecuteForUser(userA, "unsupported_quantum_sim", "Run");
        assertEquals(false, unsupported.get("ok"));
        assertEquals("not_connected_or_unsupported", unsupported.get("status"));

        // Disconnect affects only UserA
        assertEquals("DISCONNECTED", engine.disconnectUserConnection(userA, "chatgpt-web").get("user_connection_status"));
        assertEquals(false, router.routeAndExecuteForUser(userA, "coding_assistance", "Test").get("ok"));
    }

    @Test
    void classifiesVisibleUiAuthAndHandlesStaleSessionSafely() {
        assertEquals("UNAUTHENTICATED_OPEN_TAB", AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(
                Map.of("ok", true, "elements", List.of(Map.of("category", "link", "label", "Pricing")))
        ));
        assertEquals("LOGIN_REQUIRED", AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(
                Map.of("ok", true, "elements", List.of(Map.of("category", "button", "label", "Log in")))
        ));
        assertEquals("CAPTCHA_DETECTED", AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(
                Map.of("ok", true, "elements", List.of(Map.of("category", "button", "label", "Verify you are human")))
        ));
        assertEquals("AUTHENTICATED", AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(
                Map.of("ok", true, "elements", List.of(Map.of("category", "composer", "role", "textbox", "disabled", false, "label", "Ask ChatGPT")))
        ));

        engine.discoverCandidate("chatgpt-web", "ChatGPT Web", "OpenAI", "https://chatgpt.com/",
                "ai_provider", Set.of("reasoning_assistance"), List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI),
                "browser_session", "web_session");
        engine.evaluateCandidate("chatgpt-web", true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
        engine.authorizeConnection(userA, "chatgpt-web");
        engine.authorizeConnection(userB, "chatgpt-web");

        // No open ChatGPT tab -> stale_session for userA only
        router.registerAdapter(AuthenticatedBrowserBridgeAdapter.ADAPTER_ID, new AuthenticatedBrowserBridgeAdapter(payload ->
                Map.of("ok", true, "tabs", List.of(Map.of("tabId", 1, "url", "http://localhost:5173/voice")))
        ));
        Map<String, Object> staleRes = router.routeAndExecuteForUser(userA, "reasoning_assistance", "Check");
        assertEquals(false, staleRes.get("ok"));
        assertEquals("waiting_user", staleRes.get("status"));
        assertEquals("stale_session", staleRes.get("reason"));
        assertEquals("STALE_SESSION", registry.getUserConnection(userA.getId(), "chatgpt-web").orElseThrow().getConnectionStatus());
        assertEquals("CONNECTED", registry.getUserConnection(userB.getId(), "chatgpt-web").orElseThrow().getConnectionStatus());
    }
}
