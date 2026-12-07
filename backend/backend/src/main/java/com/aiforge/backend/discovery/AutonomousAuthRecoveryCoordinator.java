package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Autonomous Provider Authentication Recovery Coordinator (Step 48D).
 *
 * Identifies AUTH_REQUIRED / STALE_SESSION web providers, opens official login pages
 * one provider at a time via the connected Chrome profile, monitors visible UI state
 * through LIST_TABS + DISCOVER_UI, surfaces meaningful WAITING_USER blockers for
 * login/MFA/CAPTCHA/consent, and automatically transitions to CONNECTED as soon as
 * visible UI authentication is verified.
 *
 * Never reads cookies, passwords, tokens, or browser storage.
 * Never bypasses login, MFA, or CAPTCHA challenges.
 */
@Service
public class AutonomousAuthRecoveryCoordinator {

    private static final Duration OPEN_TAB_COOLDOWN = Duration.ofMinutes(5);

    private final UniversalDiscoveryEngine discoveryEngine;
    private final DynamicCapabilityRegistry registry;
    private final AutonomousProviderOnboardingService.BridgeCommandExecutor bridgeExecutor;
    private final ReentrantLock recoveryLock = new ReentrantLock();
    private final Map<String, Instant> lastOpenedAt = new ConcurrentHashMap<>();

    @Autowired
    public AutonomousAuthRecoveryCoordinator(
            UniversalDiscoveryEngine discoveryEngine,
            DynamicCapabilityRegistry registry
    ) {
        this(
                discoveryEngine,
                registry,
                new AuthenticatedBrowserBridgeAdapter()::executeRawBridgeCommand
        );
    }

    public AutonomousAuthRecoveryCoordinator(
            UniversalDiscoveryEngine discoveryEngine,
            DynamicCapabilityRegistry registry,
            AutonomousProviderOnboardingService.BridgeCommandExecutor bridgeExecutor
    ) {
        this.discoveryEngine = discoveryEngine;
        this.registry = registry;
        this.bridgeExecutor = bridgeExecutor;
    }

    public Map<String, Object> recoverPendingProviders(User user) {
        if (user == null || user.getId() == null) {
            return Map.of("ok", false, "status", "invalid_user");
        }
        if (!recoveryLock.tryLock()) {
            return Map.of("ok", true, "status", "already_running");
        }
        try {
            return executeRecoveryForUser(user);
        } finally {
            recoveryLock.unlock();
        }
    }

    private Map<String, Object> executeRecoveryForUser(User user) {
        Map<String, Map<String, Object>> liveTabsByHost = fetchLiveTabsByHost();
        if (liveTabsByHost.isEmpty()) {
            return Map.of("ok", false, "status", "bridge_unavailable_or_no_tabs");
        }

        List<CapabilityManifest> manifests = registry.listAll();
        List<String> recovered = new ArrayList<>();
        List<String> waitingUser = new ArrayList<>();
        List<String> openedTabs = new ArrayList<>();
        boolean openedNewTabThisCycle = false;

        // Check if any web provider already has an open tab in WAITING_USER
        boolean hasActiveOpenLoginTab = false;
        for (CapabilityManifest m : manifests) {
            if (!isRecoverableWebManifest(m)) {
                continue;
            }
            UserProviderConnection conn = registry.getUserConnection(user.getId(), m.id()).orElse(null);
            if (conn != null && "WAITING_USER".equals(conn.getConnectionStatus())) {
                String host = extractHost(m.officialDomain());
                if (liveTabsByHost.containsKey(host) || liveTabsByHost.containsKey(stripWww(host))) {
                    hasActiveOpenLoginTab = true;
                    break;
                }
            }
        }

        for (CapabilityManifest m : manifests) {
            if (!isRecoverableWebManifest(m)) {
                continue;
            }
            UserProviderConnection conn = registry.getUserConnection(user.getId(), m.id()).orElse(null);
            String connStatus = conn != null ? conn.getConnectionStatus() : "DISCONNECTED";
            if (!"AUTH_REQUIRED".equals(connStatus)
                    && !"WAITING_USER".equals(connStatus)
                    && !"STALE_SESSION".equals(connStatus)) {
                continue;
            }

            String host = extractHost(m.officialDomain());
            Map<String, Object> tab = findTab(liveTabsByHost, host);

            // If no tab is open yet, open at most ONE login page per cycle when no other login tab is already awaiting user
            if (tab == null) {
                if (openedNewTabThisCycle || hasActiveOpenLoginTab) {
                    continue;
                }
                String cooldownKey = user.getId() + ":" + m.id();
                Instant prev = lastOpenedAt.get(cooldownKey);
                if (prev != null && Instant.now().isBefore(prev.plus(OPEN_TAB_COOLDOWN))) {
                    continue;
                }
                try {
                    Map<String, Object> openRes = bridgeExecutor.execute(commandPayload(
                            "OPEN_TAB", Map.of("url", m.officialDomain(), "active", false)
                    ));
                    if (Boolean.TRUE.equals(openRes.get("ok"))) {
                        lastOpenedAt.put(cooldownKey, Instant.now());
                        openedNewTabThisCycle = true;
                        openedTabs.add(m.id());
                        registry.upsertUserConnection(
                                user,
                                m.id(),
                                "WAITING_USER",
                                IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                                "Opened " + m.officialDomain() + " in Chrome — waiting for user login, MFA, or CAPTCHA"
                        );
                        waitingUser.add(m.id());
                    }
                } catch (Exception ignored) {
                }
                continue;
            }

            // Tab exists: inspect visible UI via DISCOVER_UI
            Object tabId = tab.get("tabId");
            try {
                Map<String, Object> uiRes = bridgeExecutor.execute(commandPayload(
                        "DISCOVER_UI", Map.of("tabId", tabId, "maxItems", 80)
                ));
                String authState = AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(uiRes);

                if ("AUTHENTICATED".equals(authState)) {
                    discoveryEngine.evaluateCandidate(m.id(), true, AuthenticatedBrowserBridgeAdapter.ADAPTER_ID);
                    registry.upsertUserConnection(
                            user,
                            m.id(),
                            "CONNECTED",
                            IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                            null
                    );
                    recovered.add(m.id());
                } else if ("CAPTCHA_DETECTED".equals(authState)) {
                    registry.upsertUserConnection(
                            user,
                            m.id(),
                            "WAITING_USER",
                            IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                            "Visible CAPTCHA/human verification required on " + host
                    );
                    waitingUser.add(m.id());
                } else if ("LOGIN_REQUIRED".equals(authState) || "UNAUTHENTICATED_OPEN_TAB".equals(authState)) {
                    registry.upsertUserConnection(
                            user,
                            m.id(),
                            "WAITING_USER",
                            IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                            "Waiting for user sign-in on " + host + " (" + authState + ")"
                    );
                    waitingUser.add(m.id());
                } else {
                    registry.upsertUserConnection(
                            user,
                            m.id(),
                            "STALE_SESSION",
                            IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                            "Browser session stale (" + authState + ")"
                    );
                }
            } catch (Exception e) {
                registry.upsertUserConnection(
                        user,
                        m.id(),
                        "STALE_SESSION",
                        IntegrationMechanism.AUTHENTICATED_BROWSER_UI.name(),
                        "Bridge inspection failed: " + e.getMessage()
                );
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("status", "recovery_sweep_completed");
        out.put("recovered_providers", recovered);
        out.put("waiting_user_providers", waitingUser);
        out.put("opened_login_tabs", openedTabs);
        return out;
    }

    private static boolean isRecoverableWebManifest(CapabilityManifest m) {
        if (m == null) {
            return false;
        }
        if (m.lifecycleState() == DiscoveryLifecycleState.UNAVAILABLE
                || m.lifecycleState() == DiscoveryLifecycleState.DEPRECATED) {
            return false;
        }
        if (!m.integrationMechanisms().contains(IntegrationMechanism.AUTHENTICATED_BROWSER_UI)) {
            return false;
        }
        return UniversalDiscoveryEngine.isSafeOfficialUrl(m.officialDomain());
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

    private static Map<String, Object> findTab(Map<String, Map<String, Object>> tabs, String host) {
        if (tabs.containsKey(host)) {
            return tabs.get(host);
        }
        String stripped = stripWww(host);
        if (tabs.containsKey(stripped)) {
            return tabs.get(stripped);
        }
        return tabs.get("www." + stripped);
    }

    private static String stripWww(String host) {
        return host.startsWith("www.") ? host.substring(4) : host;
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
