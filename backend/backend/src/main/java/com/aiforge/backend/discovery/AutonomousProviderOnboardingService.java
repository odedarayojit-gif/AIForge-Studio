package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Event-driven, idempotent, concurrency-safe Autonomous Provider Onboarding Orchestrator.
 *
 * Executes lifecycle automatically:
 * DISCOVERED -> EVALUATING -> SUPPORTED -> AUTHENTICATION_VERIFIED
 * -> USER_CONNECTION_REGISTERED -> CONNECTED -> CAPABILITY_ROUTING_READY
 *
 * Triggers:
 * - Backend startup (ApplicationReadyEvent)
 * - Authenticated user activity
 * - Desktop Companion / Chrome bridge connection
 * - Periodic health check & stale-session recovery sweep
 */
@Service
public class AutonomousProviderOnboardingService {

    private static final Logger log = LoggerFactory.getLogger(AutonomousProviderOnboardingService.class);

    public record ProviderDescriptor(
            String id,
            String name,
            String vendor,
            String officialDomain,
            String category,
            Set<String> capabilities,
            List<IntegrationMechanism> mechanisms,
            String authRequirement,
            String desktopExecutableRelativePath
    ) {}

    @FunctionalInterface
    public interface BridgeCommandExecutor {
        Map<String, Object> execute(Map<String, Object> payload) throws Exception;
    }

    @FunctionalInterface
    public interface DesktopAppDetector {
        boolean isInstalled(ProviderDescriptor descriptor);
    }

    private static final List<ProviderDescriptor> REFERENCE_CATALOG = List.of(
            new ProviderDescriptor(
                    "chatgpt-web", "ChatGPT Web", "OpenAI", "https://chatgpt.com/", "ai_provider",
                    Set.of("research_assistance", "reasoning_assistance", "coding_assistance", "read_only_doc_analysis"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", null
            ),
            new ProviderDescriptor(
                    "claude-web", "Claude Web", "Anthropic", "https://claude.ai/", "ai_provider",
                    Set.of("research_assistance", "reasoning_assistance", "coding_assistance", "read_only_doc_analysis"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", null
            ),
            new ProviderDescriptor(
                    "gemini-web", "Gemini Web", "Google", "https://gemini.google.com/", "ai_provider",
                    Set.of("research_assistance", "reasoning_assistance", "coding_assistance"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", null
            ),
            new ProviderDescriptor(
                    "deepseek-web", "DeepSeek Web", "DeepSeek", "https://chat.deepseek.com/", "ai_provider",
                    Set.of("research_assistance", "reasoning_assistance", "coding_assistance"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", null
            ),
            new ProviderDescriptor(
                    "kimi-web", "Kimi Web", "Moonshot AI", "https://www.kimi.com/", "ai_provider",
                    Set.of("research_assistance", "reasoning_assistance", "read_only_doc_analysis"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", null
            ),
            new ProviderDescriptor(
                    "perplexity-web", "Perplexity", "Perplexity AI", "https://www.perplexity.ai/", "ai_provider",
                    Set.of("research_assistance", "read_only_doc_analysis"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI), "browser_session", null
            ),
            new ProviderDescriptor(
                    "antigravity-ide", "Antigravity", "Google", "https://antigravity.dev/", "ide_dev_tool",
                    Set.of("coding_ide_assistance"),
                    List.of(IntegrationMechanism.UNIVERSAL_DESKTOP_UIA), "local_desktop_app",
                    "antigravity/Antigravity.exe"
            ),
            new ProviderDescriptor(
                    "cursor-ide", "Cursor", "Anysphere", "https://cursor.com/", "ide_dev_tool",
                    Set.of("coding_ide_assistance"),
                    List.of(IntegrationMechanism.UNIVERSAL_DESKTOP_UIA), "local_desktop_app",
                    "cursor/Cursor.exe"
            ),
            new ProviderDescriptor(
                    "windsurf-ide", "Windsurf", "Codeium", "https://codeium.com/", "ide_dev_tool",
                    Set.of("coding_ide_assistance"),
                    List.of(IntegrationMechanism.UNIVERSAL_DESKTOP_UIA), "local_desktop_app",
                    "windsurf/Windsurf.exe"
            )
    );

    private static final Set<String> VERIFIED_AI_HOSTS = Set.of(
            "chatgpt.com", "chat.openai.com", "claude.ai", "gemini.google.com",
            "chat.deepseek.com", "kimi.moonshot.cn", "kimi.ai", "www.perplexity.ai", "perplexity.ai",
            "grok.com", "poe.com", "chat.mistral.ai", "huggingface.co"
    );

    private final UniversalDiscoveryEngine discoveryEngine;
    private final DynamicCapabilityRegistry registry;
    private final CapabilityRouterService routerService;
    private final UserRepository userRepository;
    private final BridgeCommandExecutor bridgeExecutor;
    private final DesktopAppDetector desktopDetector;

    private final ReentrantLock cycleLock = new ReentrantLock();
    private final Map<String, Integer> failureCounts = new ConcurrentHashMap<>();
    private final Map<String, Instant> backoffUntil = new ConcurrentHashMap<>();

    @Value("${aiforge.providers.onboarding.enabled:false}")
    private boolean onboardingEnabled = false;

    @Autowired(required = false)
    private AutonomousAuthRecoveryCoordinator authRecoveryCoordinator;

    @Autowired
    public AutonomousProviderOnboardingService(
            UniversalDiscoveryEngine discoveryEngine,
            DynamicCapabilityRegistry registry,
            CapabilityRouterService routerService,
            UserRepository userRepository
    ) {
        this(
                discoveryEngine,
                registry,
                routerService,
                userRepository,
                new AuthenticatedBrowserBridgeAdapter()::executeRawBridgeCommand,
                AutonomousProviderOnboardingService::defaultDesktopDetector
        );
    }

    public AutonomousProviderOnboardingService(
            UniversalDiscoveryEngine discoveryEngine,
            DynamicCapabilityRegistry registry,
            CapabilityRouterService routerService,
            UserRepository userRepository,
            BridgeCommandExecutor bridgeExecutor,
            DesktopAppDetector desktopDetector
    ) {
        this.discoveryEngine = discoveryEngine;
        this.registry = registry;
        this.routerService = routerService;
        this.userRepository = userRepository;
        this.bridgeExecutor = bridgeExecutor;
        this.desktopDetector = desktopDetector;
    }

    public boolean isOnboardingEnabled() {
        return onboardingEnabled;
    }

    public void setOnboardingEnabled(boolean onboardingEnabled) {
        this.onboardingEnabled = onboardingEnabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!onboardingEnabled) {
            return;
        }
        runOnboardingCycleSafe(null, "application_startup");
    }

    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    public void scheduledHealthAndRecoverySweep() {
        if (!onboardingEnabled) {
            return;
        }
        runOnboardingCycleSafe(null, "scheduled_health_sweep");
    }

    public void onCompanionBridgeConnected() {
        if (!onboardingEnabled) {
            return;
        }
        runOnboardingCycleSafe(null, "companion_bridge_connected");
    }

    public void onUserAuthenticated(User user) {
        if (!onboardingEnabled || user == null || user.getId() == null) {
            return;
        }
        runOnboardingCycleSafe(user, "user_authenticated");
    }

    public void triggerAsyncOnboarding(String reason) {
        if (!onboardingEnabled) {
            return;
        }
        Thread.ofVirtual().name("autonomous-onboarding").start(() -> runOnboardingCycleSafe(null, reason));
    }

    public Map<String, Object> runOnboardingCycleSafe(User explicitUser, String trigger) {
        if (!onboardingEnabled) {
            return Map.of(
                    "ok", true,
                    "status", "onboarding_disabled",
                    "trigger", trigger == null ? "" : trigger
            );
        }
        return runExplicitOnboardingCycle(explicitUser, trigger);
    }

    /**
     * Explicit, separately controlled onboarding entry point that can be invoked intentionally
     * by an operator-initiated workflow even when automatic startup/scheduled onboarding is off.
     */
    public Map<String, Object> runExplicitOnboardingCycle(User explicitUser, String trigger) {
        if (!cycleLock.tryLock()) {
            return Map.of("ok", true, "status", "already_running", "trigger", trigger);
        }
        try {
            return executeOnboardingCycle(explicitUser, trigger);
        } catch (Exception e) {
            log.warn("Autonomous onboarding cycle failed ({}): {}", trigger, e.getMessage());
            return Map.of("ok", false, "status", "onboarding_error", "message", e.getMessage());
        } finally {
            cycleLock.unlock();
        }
    }

    private Map<String, Object> executeOnboardingCycle(User explicitUser, String trigger) {
        List<User> targetUsers = resolveTargetUsers(explicitUser);
        Map<String, Map<String, Object>> liveTabsByHost = fetchLiveTabsByHost();

        List<String> onboarded = new ArrayList<>();
        List<String> connected = new ArrayList<>();

        // 1. Evaluate reference catalog providers (web + desktop)
        for (ProviderDescriptor desc : REFERENCE_CATALOG) {
            onboarded.add(desc.id());
            boolean isDesktop = desc.mechanisms().contains(IntegrationMechanism.UNIVERSAL_DESKTOP_UIA);

            discoveryEngine.discoverCandidate(
                    desc.id(), desc.name(), desc.vendor(), desc.officialDomain(),
                    List.of(desc.officialDomain()), "autonomous_onboarding:" + trigger,
                    desc.category(), desc.capabilities(), desc.mechanisms(),
                    desc.authRequirement(), "official_session", false
            );

            if (isDesktop) {
                boolean installed = desktopDetector.isInstalled(desc);
                if (installed) {
                    discoveryEngine.evaluateCandidate(desc.id(), true, "universal-desktop-uia");
                    for (User u : targetUsers) {
                        registry.upsertUserConnection(
                                u, desc.id(), "CONNECTED",
                                IntegrationMechanism.UNIVERSAL_DESKTOP_UIA.name(), null
                        );
                    }
                    connected.add(desc.id());
                } else {
                    discoveryEngine.evaluateCandidate(desc.id(), true, "universal-desktop-uia");
                    registry.updateLifecycleState(desc.id(), DiscoveryLifecycleState.UNAVAILABLE);
                    for (User u : targetUsers) {
                        registry.upsertUserConnection(
                                u, desc.id(), "UNAVAILABLE",
                                IntegrationMechanism.UNIVERSAL_DESKTOP_UIA.name(),
                                "Desktop application not installed on host"
                        );
                    }
                }
                continue;
            }

            discoveryEngine.evaluateCandidate(desc.id(), true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
            evaluateWebProviderForUsers(desc.id(), desc.officialDomain(), liveTabsByHost, targetUsers, connected);
        }

        // 2. Dynamic discovery of unknown/new official AI tabs open in Chrome (no fixed whitelist)
        for (Map.Entry<String, Map<String, Object>> entry : liveTabsByHost.entrySet()) {
            String host = entry.getKey();
            if (isKnownCatalogHost(host) || !isVerifiedDynamicAiHost(host)) {
                continue;
            }
            String dynamicId = host.replaceAll("[^a-z0-9]+", "-");
            String officialUrl = "https://" + host + "/";
            if (!UniversalDiscoveryEngine.isSafeOfficialUrl(officialUrl)) {
                continue;
            }
            Map<String, Object> disc = discoveryEngine.discoverCandidate(
                    dynamicId, host, host, officialUrl,
                    List.of(officialUrl), "dynamic_browser_tab",
                    "ai_provider", Set.of("research_assistance", "read_only_doc_analysis"),
                    List.of(IntegrationMechanism.AUTHENTICATED_BROWSER_UI),
                    "browser_session", "unverified", false
            );
            if (!Boolean.TRUE.equals(disc.get("ok"))) {
                continue;
            }
            discoveryEngine.evaluateCandidate(dynamicId, true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
            onboarded.add(dynamicId);
            evaluateWebProviderForUsers(dynamicId, officialUrl, liveTabsByHost, targetUsers, connected);
        }

        if (authRecoveryCoordinator != null && !liveTabsByHost.isEmpty()) {
            for (User u : targetUsers) {
                authRecoveryCoordinator.recoverPendingProviders(u);
            }
        }

        return Map.of(
                "ok", true,
                "status", "cycle_completed",
                "trigger", trigger,
                "onboarded_count", onboarded.size(),
                "connected_providers", connected
        );
    }

    private void evaluateWebProviderForUsers(
            String providerId,
            String officialDomain,
            Map<String, Map<String, Object>> liveTabsByHost,
            List<User> targetUsers,
            List<String> connectedOut
    ) {
        if (isInBackoff(providerId)) {
            return;
        }
        String host = extractHost(officialDomain);
        Map<String, Object> matchedTab = liveTabsByHost.get(host);
        if (matchedTab == null && host.startsWith("www.")) {
            matchedTab = liveTabsByHost.get(host.substring(4));
        }

        if (matchedTab == null) {
            String nextStatus = liveTabsByHost.isEmpty() ? "STALE_SESSION" : "AUTH_REQUIRED";
            String blocker = liveTabsByHost.isEmpty()
                    ? "Browser bridge unavailable or no tabs accessible"
                    : "Open and sign in to " + host + " in Chrome";
            for (User u : targetUsers) {
                UserProviderConnection existing = registry.getUserConnection(u.getId(), providerId).orElse(null);
                if (existing != null && "DISCONNECTED".equals(existing.getConnectionStatus())) {
                    continue;
                }
                String effective = existing != null && "CONNECTED".equals(existing.getConnectionStatus())
                        ? "STALE_SESSION"
                        : nextStatus;
                registry.upsertUserConnection(
                        u, providerId, effective,
                        IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(), blocker
                );
            }
            return;
        }

        Object tabId = matchedTab.get("tabId");
        try {
            Map<String, Object> uiRes = bridgeExecutor.execute(commandPayload(
                    "DISCOVER_UI", Map.of("tabId", tabId, "maxItems", 80)
            ));
            String authState = AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(uiRes);

            if ("AUTHENTICATED".equals(authState)) {
                resetBackoff(providerId);
                for (User u : targetUsers) {
                    UserProviderConnection existing = registry.getUserConnection(u.getId(), providerId).orElse(null);
                    if (existing != null && "DISCONNECTED".equals(existing.getConnectionStatus())) {
                        continue;
                    }
                    registry.upsertUserConnection(
                            u, providerId, "CONNECTED",
                            IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(), null
                    );
                }
                connectedOut.add(providerId);
                return;
            }

            String connStatus;
            String blocker;
            if ("CAPTCHA_DETECTED".equals(authState)) {
                connStatus = "WAITING_USER";
                blocker = "Visible CAPTCHA/human verification required on " + host;
            } else if ("LOGIN_REQUIRED".equals(authState) || "UNAUTHENTICATED_OPEN_TAB".equals(authState)) {
                connStatus = "AUTH_REQUIRED";
                blocker = "Sign in required on " + host + " (" + authState + ")";
            } else {
                connStatus = "STALE_SESSION";
                blocker = "Tab session became stale (" + authState + ")";
                recordBackoff(providerId);
            }

            for (User u : targetUsers) {
                registry.upsertUserConnection(
                        u, providerId, connStatus,
                        IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(), blocker
                );
            }
        } catch (Exception e) {
            recordBackoff(providerId);
            for (User u : targetUsers) {
                registry.upsertUserConnection(
                        u, providerId, "STALE_SESSION",
                        IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                        "Bridge inspection error: " + e.getMessage()
                );
            }
        }
    }

    private List<User> resolveTargetUsers(User explicitUser) {
        if (explicitUser != null && explicitUser.getId() != null) {
            return List.of(explicitUser);
        }
        if (userRepository == null) {
            return List.of();
        }
        return userRepository.findAll().stream()
                .filter(u -> u.getEmail() != null && !u.getEmail().endsWith("@aiforge.com"))
                .toList();
    }

    private Map<String, Map<String, Object>> fetchLiveTabsByHost() {
        Map<String, Map<String, Object>> byHost = new LinkedHashMap<>();
        try {
            Map<String, Object> res = bridgeExecutor.execute(commandPayload("LIST_TABS", Map.of()));
            if (res == null || !Boolean.TRUE.equals(res.get("ok"))) {
                return byHost;
            }
            Object rawTabs = res.get("tabs");
            if (!(rawTabs instanceof List<?> tabs)) {
                return byHost;
            }
            for (Object item : tabs) {
                if (!(item instanceof Map<?, ?> tab)) {
                    continue;
                }
                String url = tab.get("url") == null ? "" : String.valueOf(tab.get("url"));
                if (!UniversalDiscoveryEngine.isSafeOfficialUrl(url)) {
                    continue;
                }
                String host = extractHost(url);
                if (!host.isBlank()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) tab;
                    byHost.putIfAbsent(host, typed);
                }
            }
        } catch (Exception ignored) {
        }
        return byHost;
    }

    private boolean isKnownCatalogHost(String host) {
        for (ProviderDescriptor d : REFERENCE_CATALOG) {
            String h = extractHost(d.officialDomain());
            if (h.equals(host) || h.equals("www." + host) || ("www." + h).equals(host)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isVerifiedDynamicAiHost(String host) {
        return VERIFIED_AI_HOSTS.contains(host);
    }

    private static boolean defaultDesktopDetector(ProviderDescriptor desc) {
        String rel = desc.desktopExecutableRelativePath();
        if (rel == null || rel.isBlank()) {
            return false;
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            return false;
        }
        return Files.exists(Path.of(localAppData, "Programs", rel));
    }

    private boolean isInBackoff(String providerId) {
        Instant until = backoffUntil.get(providerId);
        return until != null && Instant.now().isBefore(until);
    }

    private void recordBackoff(String providerId) {
        int count = failureCounts.merge(providerId, 1, Integer::sum);
        long delaySeconds = Math.min(300L, 15L * (1L << Math.min(4, count - 1)));
        backoffUntil.put(providerId, Instant.now().plus(Duration.ofSeconds(delaySeconds)));
    }

    private void resetBackoff(String providerId) {
        failureCounts.remove(providerId);
        backoffUntil.remove(providerId);
    }

    private static Map<String, Object> commandPayload(String operation, Map<String, Object> args) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("browser", "Chrome");
        payload.put("operation", operation);
        payload.put("args", args);
        payload.put("requestId", UUID.randomUUID().toString().replace("-", ""));
        return payload;
    }

    private static String extractHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String candidate = rawUrl.trim().toLowerCase(Locale.ROOT);
        if (!candidate.contains("://")) {
            candidate = "https://" + candidate;
        }
        try {
            String host = URI.create(candidate).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }
}
