package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * Isolated tests for Step 48D AutonomousAuthRecoveryCoordinator.
 */
@ExtendWith(MockitoExtension.class)
class AutonomousAuthRecoveryCoordinatorTest {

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
        userA.setId(301L);
        userA.setEmail("usera@aiforge.test");

        userB = new User();
        userB.setId(302L);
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
    void opensOneLoginTabAtATimeDetectsSignInAndRestoresConnectedSession() {
        engine.discoverCandidate("claude-web", "Claude Web", "Anthropic", "https://claude.ai/",
                "ai_provider", Set.of("research_assistance"), List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI),
                "browser_session", "official");
        engine.evaluateCandidate("claude-web", true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
        registry.upsertUserConnection(userA, "claude-web", "AUTH_REQUIRED", "AUTHENTICATED_BROWSER_UI", "Sign in required");
        registry.upsertUserConnection(userB, "claude-web", "AUTH_REQUIRED", "AUTHENTICATED_BROWSER_UI", "Sign in required");

        engine.discoverCandidate("deepseek-web", "DeepSeek Web", "DeepSeek", "https://chat.deepseek.com/",
                "ai_provider", Set.of("reasoning_assistance"), List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI),
                "browser_session", "official");
        engine.evaluateCandidate("deepseek-web", true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
        registry.upsertUserConnection(userA, "deepseek-web", "AUTH_REQUIRED", "AUTHENTICATED_BROWSER_UI", "Sign in required");

        // Unavailable desktop app (Cursor) must remain UNAVAILABLE
        engine.discoverCandidate("cursor-ide", "Cursor", "Anysphere", "https://cursor.com/",
                "ide_dev_tool", Set.of("coding_ide_assistance"), List.of(IntegrationMechanism.UNIVERSAL_DESKTOP_UIA),
                "local_desktop_app", "official");
        engine.evaluateCandidate("cursor-ide", true, "universal-desktop-uia");
        registry.updateLifecycleState("cursor-ide", DiscoveryLifecycleState.UNAVAILABLE);
        registry.upsertUserConnection(userA, "cursor-ide", "UNAVAILABLE", "UNIVERSAL_DESKTOP_UIA", "Not installed");

        AtomicInteger openTabCalls = new AtomicInteger(0);
        List<Map<String, Object>> tabs = new ArrayList<>();
        tabs.add(Map.of("tabId", 10, "url", "https://chat.deepseek.com/sign_in"));
        Map<Integer, Map<String, Object>> uiByTab = new ConcurrentHashMap<>();
        uiByTab.put(10, Map.of(
                "ok", true,
                "url", "https://chat.deepseek.com/sign_in",
                "elements", List.of(Map.of("category", "composer", "role", "textbox", "disabled", false, "label", "Phone number / email"))
        ));

        AutonomousAuthRecoveryCoordinator coordinator = new AutonomousAuthRecoveryCoordinator(
                engine,
                registry,
                payload -> {
                    String op = String.valueOf(payload.get("operation"));
                    if ("LIST_TABS".equals(op)) {
                        return Map.of("ok", true, "tabs", List.copyOf(tabs));
                    }
                    if ("OPEN_TAB".equals(op)) {
                        openTabCalls.incrementAndGet();
                        tabs.add(Map.of("tabId", 20, "url", "https://claude.ai/login"));
                        uiByTab.put(20, Map.of("ok", true, "url", "https://claude.ai/login", "elements", List.of()));
                        return Map.of("ok", true, "tabId", 20);
                    }
                    if ("DISCOVER_UI".equals(op)) {
                        Integer tabId = (Integer) ((Map<?, ?>) payload.get("args")).get("tabId");
                        return uiByTab.getOrDefault(tabId, Map.of("ok", false));
                    }
                    return Map.of("ok", false);
                }
        );

        // Pass 1: Opens ONLY claude-web (one at a time); deepseek-web /sign_in stays WAITING_USER; cursor-ide stays UNAVAILABLE
        Map<String, Object> pass1 = coordinator.recoverPendingProviders(userA);
        assertEquals(true, pass1.get("ok"));
        assertEquals(1, openTabCalls.get());
        assertEquals("WAITING_USER", registry.getUserConnection(userA.getId(), "claude-web").orElseThrow().getConnectionStatus());
        assertEquals("WAITING_USER", registry.getUserConnection(userA.getId(), "deepseek-web").orElseThrow().getConnectionStatus());
        assertEquals("UNAVAILABLE", registry.getUserConnection(userA.getId(), "cursor-ide").orElseThrow().getConnectionStatus());
        // Cross-user isolation: userB remains AUTH_REQUIRED
        assertEquals("AUTH_REQUIRED", registry.getUserConnection(userB.getId(), "claude-web").orElseThrow().getConnectionStatus());

        // Duplicate sweep does NOT open a second tab
        coordinator.recoverPendingProviders(userA);
        assertEquals(1, openTabCalls.get());

        // User completes Claude login -> redirected to /new with enabled composer
        tabs.set(1, Map.of("tabId", 20, "url", "https://claude.ai/new"));
        uiByTab.put(20, Map.of(
                "ok", true,
                "url", "https://claude.ai/new",
                "elements", List.of(Map.of("category", "composer", "role", "textbox", "disabled", false, "label", "Ask Claude"))
        ));

        Map<String, Object> pass2 = coordinator.recoverPendingProviders(userA);
        assertEquals(true, pass2.get("ok"));
        assertEquals("CONNECTED", registry.getUserConnection(userA.getId(), "claude-web").orElseThrow().getConnectionStatus());
        // Capability routing resumes for userA
        router.registerAdapter(AuthenticatedBrowserBridgeAdapter.ADAPTER_ID, (m, in) ->
                new CapabilityRouterService.AdapterResult(true, "ok", "Claude ready", true, 5L, null));
        Map<String, Object> routed = router.routeAndExecuteForUser(userA, "research_assistance", "Check");
        assertEquals(true, routed.get("ok"));
        assertEquals("claude-web", routed.get("provider_id"));
    }
}
