package com.aiforge.backend.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * Provider-neutral {@link CapabilityRouterService.ProviderExecutionAdapter} for
 * {@link IntegrationMechanism#AUTHENTICATED_BROWSER_UI} providers.
 *
 * Uses the existing local Desktop Companion browser bridge (127.0.0.1:38476) to:
 * 1. Dynamically resolve a matching tab via LIST_TABS (never hardcoding tab IDs).
 * 2. Classify authentication strictly from visible DOM UI via DISCOVER_UI
 *    (never reading cookies, passwords, tokens, or browser storage).
 * 3. Execute read-only page inspection (READ_PAGE_CONTENT) when authenticated,
 *    never sending unapproved external messages.
 */
public class AuthenticatedBrowserBridgeAdapter implements CapabilityRouterService.ProviderExecutionAdapter {

    public static final String ADAPTER_ID = "authenticated-browser-ui";
    private static final String DEFAULT_COMPANION_URL = "http://127.0.0.1:38476/browser/command";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> CAPTCHA_LABELS = List.of(
            "verify you are human", "captcha", "cloudflare", "turnstile", "hcaptcha", "recaptcha"
    );
    private static final List<String> LOGIN_LABELS = List.of(
            "log in", "login", "sign in", "signin", "continue with google",
            "continue with microsoft", "continue with apple", "create account",
            "sign up", "forgot password", "phone number / email"
    );

    @FunctionalInterface
    public interface BridgeTransport {
        Map<String, Object> postCommand(Map<String, Object> payload) throws Exception;
    }

    private final BridgeTransport transport;

    public AuthenticatedBrowserBridgeAdapter() {
        this(defaultHttpTransport(DEFAULT_COMPANION_URL));
    }

    public AuthenticatedBrowserBridgeAdapter(BridgeTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
    }

    public Map<String, Object> executeRawBridgeCommand(Map<String, Object> payload) throws Exception {
        return transport.postCommand(payload);
    }

    @Override
    public CapabilityRouterService.AdapterResult execute(CapabilityManifest manifest, String taskInput) {
        long start = System.currentTimeMillis();
        if (manifest == null || !UniversalDiscoveryEngine.isSafeOfficialUrl(manifest.officialDomain())) {
            return new CapabilityRouterService.AdapterResult(
                    false, "unavailable", null, false, elapsed(start), "Invalid or unsafe provider domain."
            );
        }

        String host = extractHost(manifest.officialDomain());
        try {
            Map<String, Object> tabsRes = transport.postCommand(commandPayload("LIST_TABS", Map.of()));
            if (!Boolean.TRUE.equals(tabsRes.get("ok"))) {
                return new CapabilityRouterService.AdapterResult(
                        false, "unavailable", null, false, elapsed(start),
                        String.valueOf(tabsRes.getOrDefault("status", "bridge_unavailable"))
                );
            }

            Map<String, Object> matchedTab = findMatchingTab(tabsRes.get("tabs"), host);
            if (matchedTab == null) {
                return new CapabilityRouterService.AdapterResult(
                        false, "stale_session", null, false, elapsed(start),
                        "No open authenticated tab found for " + host
                );
            }

            Object tabId = matchedTab.get("tabId");
            Map<String, Object> uiRes = transport.postCommand(
                    commandPayload("DISCOVER_UI", Map.of("tabId", tabId, "maxItems", 80))
            );
            String authState = classifyVisibleUiAuth(uiRes);
            if ("CAPTCHA_DETECTED".equals(authState)) {
                return new CapabilityRouterService.AdapterResult(
                        false, "captcha_detected", null, false, elapsed(start),
                        "Visible CAPTCHA gate detected on " + host
                );
            }
            if ("LOGIN_REQUIRED".equals(authState) || "UNAUTHENTICATED_OPEN_TAB".equals(authState)) {
                return new CapabilityRouterService.AdapterResult(
                        false, "auth_required", null, false, elapsed(start),
                        "Visible authenticated workspace UI not present (" + authState + ")."
                );
            }
            if ("STALE_SESSION".equals(authState) || !"AUTHENTICATED".equals(authState)) {
                return new CapabilityRouterService.AdapterResult(
                        false, "stale_session", null, false, elapsed(start),
                        "Browser tab session is stale or unavailable (" + authState + ")."
                );
            }

            Map<String, Object> pageRes = transport.postCommand(
                    commandPayload("READ_PAGE_CONTENT", Map.of("tabId", tabId, "maxLength", 2000))
            );
            if (!Boolean.TRUE.equals(pageRes.get("ok"))) {
                return new CapabilityRouterService.AdapterResult(
                        false, "stale_session", null, false, elapsed(start),
                        String.valueOf(pageRes.getOrDefault("status", "read_failed"))
                );
            }

            String content = String.valueOf(pageRes.getOrDefault("content", pageRes.getOrDefault("text", "")));
            if (content.isBlank()) {
                content = "Authenticated browser session verified for " + host + " (tabId=" + tabId + ").";
            }
            return new CapabilityRouterService.AdapterResult(
                    true, "ok", content, true, elapsed(start), null
            );
        } catch (Exception e) {
            return new CapabilityRouterService.AdapterResult(
                    false, "unavailable", null, false, elapsed(start), e.getMessage()
            );
        }
    }

    public static String classifyVisibleUiAuth(Map<String, Object> uiRes) {
        if (uiRes == null || !Boolean.TRUE.equals(uiRes.get("ok"))) {
            String status = uiRes == null ? "unavailable" : String.valueOf(uiRes.getOrDefault("status", "unavailable"));
            if ("tab_not_found".equals(status) || "no_such_tab".equals(status)
                    || "session_expired".equals(status) || "stale_session".equals(status)) {
                return "STALE_SESSION";
            }
            return "UNAVAILABLE";
        }
        String url = uiRes.get("url") == null ? "" : String.valueOf(uiRes.get("url")).toLowerCase(Locale.ROOT);
        if (url.contains("/login") || url.contains("/signin") || url.contains("/sign-in")
                || url.contains("/sign_in") || url.contains("/signup") || url.contains("/sign_up")
                || url.contains("/oauth") || url.contains("/auth/")) {
            return "LOGIN_REQUIRED";
        }
        Object rawElements = uiRes.get("elements");
        if (!(rawElements instanceof List<?> elements)) {
            return "UNAUTHENTICATED_OPEN_TAB";
        }

        boolean hasEnabledComposer = false;
        StringBuilder labels = new StringBuilder();
        for (Object item : elements) {
            if (!(item instanceof Map<?, ?> el)) {
                continue;
            }
            String label = el.get("label") == null ? "" : String.valueOf(el.get("label")).trim();
            String role = el.get("role") == null ? "" : String.valueOf(el.get("role")).trim().toLowerCase(Locale.ROOT);
            String category = el.get("category") == null ? "" : String.valueOf(el.get("category")).trim().toLowerCase(Locale.ROOT);
            boolean disabled = Boolean.TRUE.equals(el.get("disabled"));
            if (!label.isEmpty()) {
                labels.append(label.toLowerCase(Locale.ROOT)).append(" | ");
            }
            if (!disabled && ("composer".equals(category) || "textbox".equals(role))) {
                hasEnabledComposer = true;
            }
        }
        String joined = labels.toString();
        for (String tok : CAPTCHA_LABELS) {
            if (joined.contains(tok)) {
                return "CAPTCHA_DETECTED";
            }
        }
        if (!hasEnabledComposer) {
            for (String tok : LOGIN_LABELS) {
                if (joined.contains(tok)) {
                    return "LOGIN_REQUIRED";
                }
            }
            return "UNAUTHENTICATED_OPEN_TAB";
        }
        return "AUTHENTICATED";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> findMatchingTab(Object rawTabs, String host) {
        if (!(rawTabs instanceof List<?> tabs) || host.isBlank()) {
            return null;
        }
        for (Object item : tabs) {
            if (!(item instanceof Map<?, ?> tab)) {
                continue;
            }
            String url = tab.get("url") == null ? "" : String.valueOf(tab.get("url")).toLowerCase(Locale.ROOT);
            if (url.contains("://" + host) || url.contains("." + host)) {
                return (Map<String, Object>) tab;
            }
        }
        return null;
    }

    private static Map<String, Object> commandPayload(String operation, Map<String, Object> args) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("browser", "Chrome");
        payload.put("operation", operation);
        payload.put("args", args);
        payload.put("requestId", UUID.randomUUID().toString().replace("-", ""));
        return payload;
    }

    private static String extractHost(String officialDomain) {
        String candidate = officialDomain.trim().toLowerCase(Locale.ROOT);
        if (!candidate.contains("://")) {
            candidate = "https://" + candidate;
        }
        String host = URI.create(candidate).getHost();
        return host == null ? "" : host.toLowerCase(Locale.ROOT);
    }

    private static long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }

    private static BridgeTransport defaultHttpTransport(String endpoint) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        return payload -> {
            String body = JSON.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = JSON.readValue(resp.body(), Map.class);
            return parsed;
        };
    }
}
