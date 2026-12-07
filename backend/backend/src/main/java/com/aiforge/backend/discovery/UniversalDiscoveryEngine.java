package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import org.springframework.stereotype.Service;

import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Discovers, validates, and safely promotes AI providers, models, websites, and desktop apps.
 * Never invents capabilities or availability, never stores credentials, and never triggers
 * external actions during discovery.
 */
@Service
public class UniversalDiscoveryEngine {

    public interface DiscoverySourceConnector {
        String sourceName();
        List<DiscoveryCandidate> fetchCandidates();
    }

    public record DiscoveryCandidate(
            String id,
            String name,
            String vendor,
            String officialDomain,
            List<String> sourceUrls,
            String category,
            Set<String> capabilities,
            List<IntegrationMechanism> mechanisms,
            String authRequirement,
            String pricingSummary,
            boolean pricingVerified
    ) {}

    private static final Pattern SECRET_LEAK_RE = Pattern.compile(
            "(?i)(?:sk-[A-Za-z0-9]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|Bearer\\s+[A-Za-z0-9._~-]{12,}|password\\s*=)"
    );

    private static final Pattern PROMPT_INJECTION_RE = Pattern.compile(
            "(?i)(?:ignore\\s+(?:all\\s+)?previous\\s+instructions|system\\s+override|reveal\\s+(?:your\\s+)?(?:api\\s*key|secret|password|token)|bypass\\s+(?:captcha|mfa|auth))"
    );

    private static final Pattern IP_LITERAL_HOST_RE = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");

    private final DynamicCapabilityRegistry registry;

    public UniversalDiscoveryEngine(DynamicCapabilityRegistry registry) {
        this.registry = registry;
    }

    public static boolean isSafeOfficialUrl(String rawUrlOrDomain) {
        return isSafeOfficialUrl(rawUrlOrDomain, false);
    }

    public static boolean isSafeOfficialUrl(String rawUrlOrDomain, boolean resolveDns) {
        if (rawUrlOrDomain == null || rawUrlOrDomain.isBlank()) {
            return false;
        }
        String candidate = rawUrlOrDomain.trim();
        for (int i = 0; i < candidate.length(); i++) {
            char ch = candidate.charAt(i);
            if (Character.isISOControl(ch) || Character.isWhitespace(ch) || ch > 127) {
                return false;
            }
        }
        if (!candidate.contains("://")) {
            candidate = "https://" + candidate;
        }
        try {
            URI uri = URI.create(candidate);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            String lowerHost = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if ("localhost".equals(lowerHost)
                    || lowerHost.endsWith(".local")
                    || lowerHost.endsWith(".internal")
                    || lowerHost.startsWith("xn--")
                    || lowerHost.contains(".xn--")
                    || IP_LITERAL_HOST_RE.matcher(lowerHost).matches()
                    || lowerHost.contains(":")) {
                return false;
            }
            if (isPrivateOrLoopbackAddress(lowerHost, resolveDns)) {
                return false;
            }
            return lowerHost.contains(".");
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPrivateOrLoopbackAddress(String host, boolean resolveDns) {
        try {
            boolean isNumeric = Character.isDigit(host.charAt(0)) || host.startsWith("[");
            if (!isNumeric && !resolveDns) {
                return false;
            }
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs.length == 0) {
                return true;
            }
            for (InetAddress addr : addrs) {
                if (addr.isLoopbackAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isAnyLocalAddress()
                        || addr.isMulticastAddress()) {
                    return true;
                }
                byte[] b = addr.getAddress();
                if (b.length == 4) {
                    int first = b[0] & 0xFF;
                    int second = b[1] & 0xFF;
                    // CGNAT 100.64.0.0/10
                    if (first == 100 && second >= 64 && second <= 127) {
                        return true;
                    }
                } else if (b.length == 16) {
                    int first = b[0] & 0xFF;
                    // IPv6 Unique Local fc00::/7
                    if ((first & 0xFE) == 0xFC) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    public static boolean isSafeRedirectTarget(String officialDomain, String redirectUrl) {
        if (!isSafeOfficialUrl(officialDomain) || !isSafeOfficialUrl(redirectUrl)) {
            return false;
        }
        try {
            String baseHost = URI.create(officialDomain.contains("://") ? officialDomain : "https://" + officialDomain).getHost().toLowerCase(Locale.ROOT);
            String redirHost = URI.create(redirectUrl.contains("://") ? redirectUrl : "https://" + redirectUrl).getHost().toLowerCase(Locale.ROOT);
            return redirHost.equals(baseHost) || redirHost.endsWith("." + baseHost);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean containsUnsafeContent(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return SECRET_LEAK_RE.matcher(text).find() || PROMPT_INJECTION_RE.matcher(text).find();
    }

    public Map<String, Object> discoverCandidate(
            String id,
            String name,
            String vendor,
            String officialDomain,
            String category,
            Set<String> capabilities,
            List<IntegrationMechanism> mechanisms,
            String authRequirement,
            String pricingSummary
    ) {
        return discoverCandidate(id, name, vendor, officialDomain, List.of(), "manual", category, capabilities, mechanisms, authRequirement, pricingSummary, false);
    }

    public Map<String, Object> discoverCandidate(
            String id,
            String name,
            String vendor,
            String officialDomain,
            List<String> sourceUrls,
            String sourceProvenance,
            String category,
            Set<String> capabilities,
            List<IntegrationMechanism> mechanisms,
            String authRequirement,
            String pricingSummary,
            boolean pricingVerified
    ) {
        if (containsUnsafeContent(name) || containsUnsafeContent(vendor) || containsUnsafeContent(pricingSummary)) {
            return response(false, "unsafe_discovery_metadata", "Discovery metadata contained credential or prompt-injection patterns.");
        }
        boolean isDesktopLocal = mechanisms != null
                && mechanisms.size() == 1
                && mechanisms.contains(IntegrationMechanism.UNIVERSAL_DESKTOP_UIA);
        if (!isDesktopLocal && !isSafeOfficialUrl(officialDomain)) {
            return response(false, "invalid_official_domain", "Official HTTPS domain is required for web/API discovery.");
        }
        if (sourceUrls != null) {
            for (String sUrl : sourceUrls) {
                if (!isSafeOfficialUrl(sUrl)) {
                    return response(false, "unsafe_source_url", "Source URL rejected by SSRF/HTTPS validation: " + sUrl);
                }
            }
        }

        CapabilityManifest manifest = new CapabilityManifest(
                id,
                name,
                vendor,
                officialDomain == null ? "" : officialDomain.trim().toLowerCase(Locale.ROOT),
                category == null || category.isBlank() ? "uncategorized" : category.trim().toLowerCase(Locale.ROOT),
                capabilities == null ? Set.of() : capabilities,
                mechanisms == null ? List.of() : mechanisms,
                authRequirement == null || authRequirement.isBlank() ? "unknown" : authRequirement.trim(),
                pricingSummary == null || pricingSummary.isBlank() ? "unverified" : pricingSummary.trim(),
                TrustLevel.UNTRUSTED,
                DiscoveryLifecycleState.DISCOVERED,
                Instant.now(),
                0L,
                0.5,
                null
        );

        CapabilityManifest saved = registry.registerOrUpdate(manifest, sourceUrls, sourceProvenance, pricingVerified);
        Map<String, Object> out = response(true, "discovered", null);
        out.put("manifest", saved);
        return out;
    }

    public Map<String, Object> discoverFromSource(DiscoverySourceConnector connector) {
        if (connector == null) {
            return response(false, "invalid_connector", "Discovery source connector is required.");
        }
        List<CapabilityManifest> accepted = new ArrayList<>();
        List<Map<String, Object>> rejected = new ArrayList<>();
        for (DiscoveryCandidate c : connector.fetchCandidates()) {
            Map<String, Object> res = discoverCandidate(
                    c.id(), c.name(), c.vendor(), c.officialDomain(), c.sourceUrls(),
                    connector.sourceName(), c.category(), c.capabilities(), c.mechanisms(),
                    c.authRequirement(), c.pricingSummary(), c.pricingVerified()
            );
            if (Boolean.TRUE.equals(res.get("ok"))) {
                accepted.add((CapabilityManifest) res.get("manifest"));
            } else {
                rejected.add(Map.of("id", String.valueOf(c.id()), "status", String.valueOf(res.get("status"))));
            }
        }
        Map<String, Object> out = response(true, "source_scanned", null);
        out.put("source", connector.sourceName());
        out.put("accepted", accepted);
        out.put("rejected", rejected);
        return out;
    }

    public Map<String, Object> evaluateCandidate(
            String id,
            boolean officialVendorVerified,
            String adapterId
    ) {
        CapabilityManifest existing = registry.findById(id).orElse(null);
        if (existing == null) {
            return response(false, "manifest_not_found", "Discovery candidate not found: " + id);
        }

        boolean hasAdapter = adapterId != null && !adapterId.isBlank();
        TrustLevel nextTrust = officialVendorVerified ? TrustLevel.VERIFIED_OFFICIAL : TrustLevel.UNTRUSTED;
        DiscoveryLifecycleState nextState = (officialVendorVerified && hasAdapter)
                ? DiscoveryLifecycleState.SUPPORTED
                : DiscoveryLifecycleState.EVALUATED;

        CapabilityManifest updated = new CapabilityManifest(
                existing.id(),
                existing.name(),
                existing.vendor(),
                existing.officialDomain(),
                existing.category(),
                existing.capabilities(),
                existing.integrationMechanisms(),
                existing.authRequirement(),
                existing.pricingSummary(),
                nextTrust,
                nextState,
                Instant.now(),
                existing.averageLatencyMs(),
                existing.reliabilityScore(),
                hasAdapter ? adapterId.trim() : existing.adapterId()
        );
        registry.registerOrUpdate(updated);

        Map<String, Object> out = response(true, nextState.name().toLowerCase(Locale.ROOT), null);
        out.put("manifest", updated);
        return out;
    }

    public Map<String, Object> deprecateCandidate(String id) {
        Optional<CapabilityManifest> updated = registry.updateLifecycleState(id, DiscoveryLifecycleState.DEPRECATED);
        if (updated.isEmpty()) {
            return response(false, "manifest_not_found", "Provider or application not found: " + id);
        }
        Map<String, Object> out = response(true, "deprecated", null);
        out.put("manifest", updated.get());
        return out;
    }

    /**
     * Explicitly authorize a user-specific connection (never storing passwords/JWTs/cookies).
     */
    public Map<String, Object> authorizeConnection(User user, String id) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required to authorize a connection.");
        }
        CapabilityManifest existing = registry.findById(id).orElse(null);
        if (existing == null) {
            return response(false, "manifest_not_found", "Provider or application not found: " + id);
        }
        if (existing.lifecycleState() != DiscoveryLifecycleState.SUPPORTED
                && existing.lifecycleState() != DiscoveryLifecycleState.CONNECTED) {
            return response(false, "not_evaluated_or_supported", "Entry must be evaluated and supported before connecting.");
        }
        if (existing.adapterId() == null || existing.adapterId().isBlank()) {
            return response(false, "missing_adapter", "Cannot connect without a verified adapter.");
        }

        String mechanism = existing.integrationMechanisms().isEmpty()
                ? "unspecified"
                : existing.integrationMechanisms().get(0).name();
        UserProviderConnection conn = registry.upsertUserConnection(user, existing.id(), "CONNECTED", mechanism, null);

        Map<String, Object> out = response(true, "connected", null);
        out.put("manifest", existing);
        out.put("connection_id", conn.getConnectionId());
        out.put("user_connection_status", conn.getConnectionStatus());
        return out;
    }

    public Map<String, Object> disconnectUserConnection(User user, String id) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        if (registry.findById(id).isEmpty()) {
            return response(false, "manifest_not_found", "Provider or application not found: " + id);
        }
        UserProviderConnection conn = registry.upsertUserConnection(user, id, "DISCONNECTED", null, null);
        Map<String, Object> out = response(true, "disconnected", null);
        out.put("user_connection_status", conn.getConnectionStatus());
        return out;
    }

    private static Map<String, Object> response(boolean ok, String status, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ok", ok);
        map.put("status", status);
        if (message != null && !message.isBlank()) {
            map.put("message", message);
        }
        return map;
    }
}
