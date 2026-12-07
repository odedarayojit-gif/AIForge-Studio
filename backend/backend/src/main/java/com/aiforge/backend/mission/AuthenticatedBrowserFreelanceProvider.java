package com.aiforge.backend.mission;

import com.aiforge.backend.discovery.AuthenticatedBrowserBridgeAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real freelance discovery provider backed by the local Desktop Companion
 * browser bridge (127.0.0.1:38476) and the user's existing authenticated Chrome session.
 *
 * Uses task-owned TabLease/BrowserTabOwnershipRegistry (via taskId=missionId),
 * never reads cookies or passwords, never launches a separate Playwright browser,
 * and never invents job listings when no authenticated freelance tab is present.
 */
@Component
public class AuthenticatedBrowserFreelanceProvider implements MissionProviderPort {

    public static final String PROVIDER_ID = "chrome_browser_freelance";
    private static final String DEFAULT_BRIDGE_URL = "http://127.0.0.1:38476/browser/command";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PAGINATION_PAGES = 2;

    private static final Map<String, String> SUPPORTED_LOGIN_URLS = Map.of(
            "upwork.com", "https://www.upwork.com/ab/account-security/login",
            "fiverr.com", "https://www.fiverr.com/login",
            "freelancer.com", "https://www.freelancer.com/login",
            "internshala.com", "https://internshala.com/login",
            "wellfound.com", "https://wellfound.com/login",
            "linkedin.com", "https://www.linkedin.com/login"
    );

    private static final Pattern BUDGET_PATTERN = Pattern.compile(
            "(\\$\\s*\\d+(?:[.,]\\d+)?(?:\\s*(?:-|to)\\s*\\$?\\d+(?:[.,]\\d+)?)?(?:\\s*/\\s*hr|\\s*hourly|\\s*fixed)?)",
            Pattern.CASE_INSENSITIVE
    );

    @FunctionalInterface
    public interface BridgeTransport {
        Map<String, Object> postCommand(Map<String, Object> payload) throws Exception;
    }

    private final BridgeTransport transport;

    @Autowired
    public AuthenticatedBrowserFreelanceProvider() {
        this(defaultHttpTransport(DEFAULT_BRIDGE_URL));
    }

    public AuthenticatedBrowserFreelanceProvider(BridgeTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public String providerName() {
        return "Authenticated Chrome Freelance Discovery";
    }

    @Override
    public String category() {
        return "freelance";
    }

    @Override
    public Set<String> supportedOperations() {
        return Set.of("list_tabs", "discover_ui", "search_jobs", "read_page_content");
    }

    @Override
    public boolean requiresAuthentication() {
        return true;
    }

    @Override
    public boolean supportsSubmission() {
        return false;
    }

    @Override
    public String limitations() {
        return "Read-only discovery through an already-open, authenticated Chrome tab via Desktop Companion (127.0.0.1:38476); does not bypass logins/CAPTCHAs or auto-submit applications.";
    }

    @Override
    public String authenticationUrl() {
        return SUPPORTED_LOGIN_URLS.get("upwork.com");
    }

    public Map<String, Object> inspectActiveSession(Map<String, Object> missionContext) {
        String taskId = str(missionContext != null ? missionContext.get("mission_id") : null);
        try {
            Map<String, Object> tabsRes = transport.postCommand(commandPayload("LIST_TABS", Map.of(), taskId));
            if (!Boolean.TRUE.equals(tabsRes.get("ok"))) {
                return Map.of(
                        "authenticated", false,
                        "status", "bridge_unavailable",
                        "reason", "Desktop Companion browser bridge is unavailable (" + tabsRes.getOrDefault("status", "offline") + ").",
                        "login_url", authenticationUrl()
                );
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> tabs = tabsRes.get("tabs") instanceof List<?> list
                    ? (List<Map<String, Object>>) list
                    : List.of();
            Map<String, Object> matched = findSupportedFreelanceTab(tabs);
            if (matched == null) {
                return Map.of(
                        "authenticated", false,
                        "status", "no_freelance_tab",
                        "reason", "No supported freelance website tab (e.g. Upwork, Fiverr, Freelancer, Internshala) is open in Chrome.",
                        "login_url", authenticationUrl(),
                        "supported_domains", SUPPORTED_LOGIN_URLS.keySet()
                );
            }

            Object tabId = matched.get("tabId");
            String tabUrl = str(matched.get("url"));
            String domain = extractHost(tabUrl);
            String loginUrl = resolveLoginUrl(domain);

            Map<String, Object> uiRes = transport.postCommand(
                    commandPayload("DISCOVER_UI", Map.of("tabId", tabId, "maxItems", 80), taskId)
            );
            String authClass = AuthenticatedBrowserBridgeAdapter.classifyVisibleUiAuth(uiRes);
            if ("CAPTCHA_DETECTED".equals(authClass)) {
                return Map.of(
                        "authenticated", false,
                        "status", "captcha_detected",
                        "domain", domain,
                        "tab_id", tabId,
                        "url", tabUrl,
                        "reason", "CAPTCHA gate detected on " + domain + ". Solve it directly in Chrome.",
                        "login_url", tabUrl.isEmpty() ? loginUrl : tabUrl
                );
            }
            if (!"AUTHENTICATED".equals(authClass)) {
                return Map.of(
                        "authenticated", false,
                        "status", "login_required",
                        "domain", domain,
                        "tab_id", tabId,
                        "url", tabUrl,
                        "reason", "Sign in to " + domain + " in your Chrome browser so AIForge can read verified job listings.",
                        "login_url", loginUrl
                );
            }
            return Map.of(
                    "authenticated", true,
                    "status", "authenticated",
                    "domain", domain,
                    "tab_id", tabId,
                    "url", tabUrl,
                    "login_url", loginUrl
            );
        } catch (Exception ex) {
            return Map.of(
                    "authenticated", false,
                    "status", "bridge_unavailable",
                    "reason", "Could not reach Desktop Companion browser bridge (127.0.0.1:38476): " + ex.getClass().getSimpleName(),
                    "login_url", authenticationUrl()
            );
        }
    }

    @Override
    public boolean isAuthenticated(Long userId, Map<String, Object> missionContext) {
        Map<String, Object> inspection = inspectActiveSession(missionContext);
        return Boolean.TRUE.equals(inspection.get("authenticated"));
    }

    @Override
    public List<Map<String, Object>> searchOpportunities(String query, Map<String, Object> profile, Map<String, Object> missionContext) {
        Map<String, Object> session = inspectActiveSession(missionContext);
        if (!Boolean.TRUE.equals(session.get("authenticated"))) {
            return List.of();
        }
        String taskId = str(missionContext != null ? missionContext.get("mission_id") : null);
        Object tabId = session.get("tab_id");
        String domain = str(session.get("domain"));
        String pageUrl = str(session.get("url"));

        List<Map<String, Object>> extracted = new ArrayList<>();
        for (int page = 0; page < MAX_PAGINATION_PAGES; page++) {
            try {
                Map<String, Object> pageRes = transport.postCommand(
                        commandPayload("READ_PAGE_CONTENT", Map.of("tabId", tabId, "maxLength", 6000, "reattachLease", true), taskId)
                );
                if (!Boolean.TRUE.equals(pageRes.get("ok"))) {
                    break;
                }
                String actualUrl = str(pageRes.getOrDefault("url", pageUrl));
                String content = str(pageRes.getOrDefault("content", pageRes.getOrDefault("text", "")));
                extracted.addAll(extractOpportunitiesFromVisibleContent(content, domain, actualUrl));
                // Only paginate if explicitly signaled by bridge
                if (!Boolean.TRUE.equals(pageRes.get("has_next_page")) || extracted.size() >= 10) {
                    break;
                }
                Map<String, Object> scrollRes = transport.postCommand(
                        commandPayload("SCROLL", Map.of("tabId", tabId, "direction", "down"), taskId)
                );
                if (!Boolean.TRUE.equals(scrollRes.get("ok"))) {
                    break;
                }
            } catch (Exception ignored) {
                break;
            }
        }
        return extracted;
    }

    static List<Map<String, Object>> extractOpportunitiesFromVisibleContent(String content, String domain, String sourceUrl) {
        if (content == null || content.isBlank() || sourceUrl == null || sourceUrl.isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        String[] blocks = content.split("\\n\\s*\\n+");
        int idx = 0;
        for (String block : blocks) {
            String clean = block.trim();
            if (clean.length() < 20) {
                continue;
            }
            String[] lines = clean.split("\\R");
            String title = lines[0].trim();
            if (title.length() < 8 || title.length() > 140) {
                continue;
            }
            Matcher bm = BUDGET_PATTERN.matcher(clean);
            String budget = bm.find() ? bm.group(1).trim() : "";

            List<String> skills = new ArrayList<>();
            for (String candidate : List.of("Java", "Spring Boot", "Python", "React", "PostgreSQL", "Docker", "REST", "TypeScript")) {
                if (clean.toLowerCase(Locale.ROOT).contains(candidate.toLowerCase(Locale.ROOT))) {
                    skills.add(candidate);
                }
            }

            if (budget.isEmpty() && skills.isEmpty()) {
                continue;
            }

            idx++;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("job_id", domain + "-" + idx);
            item.put("provider_id", PROVIDER_ID);
            item.put("platform", domain);
            item.put("website_domain", domain);
            item.put("source_url", sourceUrl);
            item.put("job_title", title);
            item.put("deliverables", clean.length() > 300 ? clean.substring(0, 300) + "..." : clean);
            item.put("required_skills", skills);
            item.put("budget", budget);
            item.put("payment_terms", budget.isEmpty() ? "" : "Listed on " + domain);
            item.put("verified_at", Instant.now().toString());
            item.put("extraction_source", "authenticated_chrome_dom");
            out.add(item);
        }
        return out;
    }

    private static Map<String, Object> findSupportedFreelanceTab(List<Map<String, Object>> tabs) {
        for (Map<String, Object> tab : tabs) {
            String url = str(tab.get("url")).toLowerCase(Locale.ROOT);
            String host = extractHost(url);
            if (host.isEmpty()) continue;
            for (String domain : SUPPORTED_LOGIN_URLS.keySet()) {
                if (host.equals(domain) || host.endsWith("." + domain)) {
                    return tab;
                }
            }
        }
        return null;
    }

    private static String resolveLoginUrl(String host) {
        for (Map.Entry<String, String> e : SUPPORTED_LOGIN_URLS.entrySet()) {
            if (host.equals(e.getKey()) || host.endsWith("." + e.getKey())) {
                return e.getValue();
            }
        }
        return SUPPORTED_LOGIN_URLS.get("upwork.com");
    }

    private static Map<String, Object> commandPayload(String operation, Map<String, Object> args, String taskId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("browser", "Chrome");
        payload.put("operation", operation);
        payload.put("args", args);
        if (taskId != null && !taskId.isBlank()) {
            payload.put("taskId", taskId);
        }
        payload.put("requestId", UUID.randomUUID().toString().replace("-", ""));
        return payload;
    }

    private static String extractHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        try {
            URI u = URI.create(rawUrl.contains("://") ? rawUrl.trim() : "https://" + rawUrl.trim());
            return u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        } catch (Exception ex) {
            return "";
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static BridgeTransport defaultHttpTransport(String endpoint) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        return payload -> {
            String body = JSON.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(8))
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
