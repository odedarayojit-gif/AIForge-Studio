package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * Isolated tests for Step 48C AutonomousProviderOnboardingService.
 */
@ExtendWith(MockitoExtension.class)
class AutonomousProviderOnboardingServiceTest {

    @Mock
    private DiscoveredProviderRepository providerRepo;

    @Mock
    private UserProviderConnectionRepository connectionRepo;

    @Mock
    private UserRepository userRepository;

    private DynamicCapabilityRegistry registry;
    private UniversalDiscoveryEngine engine;
    private CapabilityRouterService router;
    private User realUser;
    private User otherUser;
    private User syntheticTestUser;

    @BeforeEach
    void setUp() {
        Map<String, DiscoveredProvider> dbProviders = new ConcurrentHashMap<>();
        Map<String, UserProviderConnection> dbConnections = new ConcurrentHashMap<>();

        realUser = new User();
        realUser.setId(2L);
        realUser.setEmail("test@gmail.com");

        otherUser = new User();
        otherUser.setId(3L);
        otherUser.setEmail("demo@gmail.com");

        syntheticTestUser = new User();
        syntheticTestUser.setId(4L);
        syntheticTestUser.setEmail("postgres_tester@aiforge.com");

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
        lenient().when(userRepository.findAll()).thenReturn(List.of(realUser, syntheticTestUser));

        registry = new DynamicCapabilityRegistry(providerRepo, connectionRepo);
        engine = new UniversalDiscoveryEngine(registry);
        router = new CapabilityRouterService(registry);
    }

    @Test
    void runsAutonomousOnboardingAtStartupAndRecoversFromStaleSession() {
        AtomicBoolean chatGptTabPresent = new AtomicBoolean(true);
        AutonomousProviderOnboardingService service = new AutonomousProviderOnboardingService(
                engine,
                registry,
                router,
                userRepository,
                payload -> {
                    String op = String.valueOf(payload.get("operation"));
                    if ("LIST_TABS".equals(op)) {
                        List<Map<String, Object>> tabs = new ArrayList<>();
                        if (chatGptTabPresent.get()) {
                            tabs.add(Map.of("tabId", 688382950, "url", "https://chatgpt.com/c/abc"));
                        }
                        tabs.add(Map.of("tabId", 700, "url", "https://claude.ai/login"));
                        tabs.add(Map.of("tabId", 701, "url", "https://grok.com/"));
                        return Map.of("ok", true, "tabs", tabs);
                    }
                    if ("DISCOVER_UI".equals(op)) {
                        Object tabId = ((Map<?, ?>) payload.get("args")).get("tabId");
                        if (Integer.valueOf(688382950).equals(tabId)) {
                            return Map.of("ok", true, "elements", List.of(
                                    Map.of("category", "composer", "role", "textbox", "disabled", false, "label", "Ask ChatGPT")
                            ));
                        }
                        if (Integer.valueOf(700).equals(tabId)) {
                            return Map.of("ok", true, "elements", List.of(
                                    Map.of("category", "button", "label", "Sign in", "disabled", false)
                            ));
                        }
                        return Map.of("ok", true, "elements", List.of(
                                Map.of("category", "link", "label", "About", "disabled", false)
                        ));
                    }
                    return Map.of("ok", false);
                },
                desc -> "antigravity-ide".equals(desc.id())
        );

        Map<String, Object> cycle1 = service.runExplicitOnboardingCycle(null, "application_startup");
        assertEquals(true, cycle1.get("ok"));

        // ChatGPT verified via visible composer -> CONNECTED for realUser
        assertEquals("CONNECTED", registry.getUserConnection(realUser.getId(), "chatgpt-web").orElseThrow().getConnectionStatus());
        // Claude has login gate -> AUTH_REQUIRED (never CONNECTED)
        assertEquals("AUTH_REQUIRED", registry.getUserConnection(realUser.getId(), "claude-web").orElseThrow().getConnectionStatus());
        // Dynamic grok.com tab without composer -> AUTH_REQUIRED (never CONNECTED from URL alone)
        assertEquals("AUTH_REQUIRED", registry.getUserConnection(realUser.getId(), "grok-com").orElseThrow().getConnectionStatus());
        // Installed Antigravity -> CONNECTED; missing Cursor/Windsurf -> UNAVAILABLE
        assertEquals("CONNECTED", registry.getUserConnection(realUser.getId(), "antigravity-ide").orElseThrow().getConnectionStatus());
        assertEquals("UNAVAILABLE", registry.getUserConnection(realUser.getId(), "cursor-ide").orElseThrow().getConnectionStatus());
        // Synthetic test users are excluded from autonomous onboarding
        assertTrue(registry.getUserConnection(syntheticTestUser.getId(), "chatgpt-web").isEmpty());
        // User-scoped isolation: otherUser has no connection until authenticated
        assertTrue(registry.getUserConnection(otherUser.getId(), "chatgpt-web").isEmpty());

        // Session expires when ChatGPT tab disappears -> STALE_SESSION
        service.setOnboardingEnabled(true);
        chatGptTabPresent.set(false);
        service.scheduledHealthAndRecoverySweep();
        assertEquals("STALE_SESSION", registry.getUserConnection(realUser.getId(), "chatgpt-web").orElseThrow().getConnectionStatus());

        // Session recovers when ChatGPT tab returns with authenticated composer -> CONNECTED
        chatGptTabPresent.set(true);
        service.scheduledHealthAndRecoverySweep();
        assertEquals("CONNECTED", registry.getUserConnection(realUser.getId(), "chatgpt-web").orElseThrow().getConnectionStatus());
    }

    @Test
    void preventsDuplicateOnboardingUnderConcurrentEvents() throws Exception {
        AutonomousProviderOnboardingService service = new AutonomousProviderOnboardingService(
                engine,
                registry,
                router,
                userRepository,
                payload -> Map.of("ok", true, "tabs", List.of()),
                desc -> false
        );
        service.setOnboardingEnabled(true);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Callable<Map<String, Object>>> tasks = List.of(
                () -> service.runOnboardingCycleSafe(realUser, "startup"),
                () -> service.runOnboardingCycleSafe(realUser, "bridge"),
                () -> service.runOnboardingCycleSafe(realUser, "auth"),
                () -> service.runOnboardingCycleSafe(realUser, "sweep")
        );
        List<Future<Map<String, Object>>> futures = pool.invokeAll(tasks);
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        for (Future<Map<String, Object>> f : futures) {
            assertEquals(true, f.get().get("ok"));
        }

        long chatGptCount = registry.listAll().stream().filter(m -> "chatgpt-web".equals(m.id())).count();
        assertEquals(1L, chatGptCount);
    }

    @Test
    void disabledByDefaultSuppressesStartupScheduledAndImplicitBrowserDiscovery() {
        List<String> bridgeOperations = Collections.synchronizedList(new ArrayList<>());
        AutonomousProviderOnboardingService service = new AutonomousProviderOnboardingService(
                engine,
                registry,
                router,
                userRepository,
                payload -> {
                    bridgeOperations.add(String.valueOf(payload.get("operation")));
                    return Map.of("ok", true, "tabs", List.of());
                },
                desc -> false
        );

        assertFalse(service.isOnboardingEnabled());

        service.onApplicationReady();
        service.scheduledHealthAndRecoverySweep();
        service.onCompanionBridgeConnected();
        service.onUserAuthenticated(realUser);
        service.triggerAsyncOnboarding("manual_test_trigger");
        Map<String, Object> disabledCycle = service.runOnboardingCycleSafe(realUser, "test");

        assertEquals(true, disabledCycle.get("ok"));
        assertEquals("onboarding_disabled", disabledCycle.get("status"));
        assertTrue(bridgeOperations.isEmpty());
        assertTrue(registry.getUserConnection(realUser.getId(), "chatgpt-web").isEmpty());
    }
}
