package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Capability-based dynamic router. Routes tasks to eligible providers/applications
 * via pluggable adapters without hardcoding provider names or enums.
 */
@Service
public class CapabilityRouterService {

    public interface ProviderExecutionAdapter {
        AdapterResult execute(CapabilityManifest manifest, String taskInput);
    }

    public record AdapterResult(
            boolean ok,
            String status,
            String output,
            boolean verified,
            long latencyMs,
            String error
    ) {}

    private final DynamicCapabilityRegistry registry;
    private final Map<String, ProviderExecutionAdapter> adapters = new ConcurrentHashMap<>();

    public CapabilityRouterService(DynamicCapabilityRegistry registry) {
        this.registry = registry;
    }

    public void registerAdapter(String adapterId, ProviderExecutionAdapter adapter) {
        if (adapterId == null || adapterId.isBlank() || adapter == null) {
            throw new IllegalArgumentException("adapterId and adapter are required");
        }
        adapters.put(adapterId.trim(), adapter);
    }

    public Map<String, Object> routeAndExecute(String requiredCapability, String taskInput) {
        return routeInternal(null, requiredCapability, taskInput);
    }

    public Map<String, Object> routeAndExecuteForUser(User user, String requiredCapability, String taskInput) {
        if (user == null || user.getId() == null) {
            return Map.of("ok", false, "status", "invalid_user", "message", "Authenticated user is required.");
        }
        return routeInternal(user, requiredCapability, taskInput);
    }

    private Map<String, Object> routeInternal(User user, String requiredCapability, String taskInput) {
        List<CapabilityManifest> eligible = registry.findEligibleForCapability(requiredCapability);
        if (user != null) {
            eligible = eligible.stream()
                    .filter(m -> registry.getUserConnection(user.getId(), m.id())
                            .map(c -> "CONNECTED".equals(c.getConnectionStatus()))
                            .orElse(false))
                    .toList();
        }
        if (eligible.isEmpty()) {
            Map<String, Object> unsupported = new LinkedHashMap<>();
            unsupported.put("ok", false);
            unsupported.put("status", user != null ? "not_connected_or_unsupported" : "unsupported_capability");
            unsupported.put("required_capability", requiredCapability);
            unsupported.put("missing_adapter_requirements", List.of("No supported & user-connected adapter available for capability: " + requiredCapability));
            return unsupported;
        }

        List<String> attemptedProviders = new ArrayList<>();
        for (CapabilityManifest candidate : eligible) {
            ProviderExecutionAdapter adapter = candidate.adapterId() == null ? null : adapters.get(candidate.adapterId());
            if (adapter == null) {
                continue;
            }
            attemptedProviders.add(candidate.id());
            AdapterResult result = adapter.execute(candidate, taskInput);

            if (result == null) {
                registry.recordMeasuredOutcome(candidate.id(), false, 0L);
                continue;
            }

            if ("auth_required".equals(result.status())
                    || "captcha_detected".equals(result.status())
                    || "mfa_required".equals(result.status())
                    || "stale_session".equals(result.status())
                    || "session_expired".equals(result.status())) {
                if (user != null) {
                    String connStatus;
                    if ("auth_required".equals(result.status())) {
                        connStatus = "AUTH_REQUIRED";
                    } else if ("stale_session".equals(result.status()) || "session_expired".equals(result.status())) {
                        connStatus = "STALE_SESSION";
                    } else {
                        connStatus = "WAITING_USER";
                    }
                    registry.upsertUserConnection(user, candidate.id(), connStatus, null, result.status());
                }
                Map<String, Object> handoff = new LinkedHashMap<>();
                handoff.put("ok", false);
                handoff.put("status", "waiting_user");
                handoff.put("reason", result.status());
                handoff.put("provider_id", candidate.id());
                handoff.put("attempted_providers", attemptedProviders);
                return handoff;
            }

            if ("unavailable".equals(result.status()) || !result.ok()) {
                registry.updateLifecycleState(candidate.id(), DiscoveryLifecycleState.UNAVAILABLE);
                registry.recordMeasuredOutcome(candidate.id(), false, result.latencyMs());
                continue;
            }

            if (!result.verified() || UniversalDiscoveryEngine.containsUnsafeContent(result.output())) {
                registry.recordMeasuredOutcome(candidate.id(), false, result.latencyMs());
                Map<String, Object> rejected = new LinkedHashMap<>();
                rejected.put("ok", false);
                rejected.put("status", "unverified_or_unsafe_output");
                rejected.put("provider_id", candidate.id());
                rejected.put("message", "Provider output failed verification or prompt-injection screening.");
                rejected.put("attempted_providers", attemptedProviders);
                return rejected;
            }

            registry.recordMeasuredOutcome(candidate.id(), true, result.latencyMs());
            Map<String, Object> success = new LinkedHashMap<>();
            success.put("ok", true);
            success.put("status", "completed");
            success.put("provider_id", candidate.id());
            success.put("output", result.output());
            success.put("attempted_providers", attemptedProviders);
            return success;
        }

        Map<String, Object> failed = new LinkedHashMap<>();
        failed.put("ok", false);
        failed.put("status", attemptedProviders.isEmpty() ? "missing_adapter" : "all_providers_unavailable");
        failed.put("required_capability", requiredCapability);
        failed.put("attempted_providers", attemptedProviders);
        return failed;
    }

    public Map<String, Object> consolidateMultiProvider(
            User user,
            String requiredCapability,
            String taskInput,
            int maxProviders
    ) {
        if (user == null || user.getId() == null) {
            return Map.of("ok", false, "status", "invalid_user");
        }
        List<CapabilityManifest> eligible = registry.findEligibleForCapability(requiredCapability).stream()
                .filter(m -> registry.getUserConnection(user.getId(), m.id())
                        .map(c -> "CONNECTED".equals(c.getConnectionStatus()))
                        .orElse(false))
                .limit(Math.max(1, maxProviders))
                .toList();
        if (eligible.isEmpty()) {
            return Map.of("ok", false, "status", "not_connected_or_unsupported", "required_capability", requiredCapability);
        }

        List<Map<String, Object>> verifiedResponses = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        for (CapabilityManifest m : eligible) {
            ProviderExecutionAdapter adapter = m.adapterId() == null ? null : adapters.get(m.adapterId());
            if (adapter == null) {
                failures.add(Map.of("provider_id", m.id(), "status", "missing_adapter"));
                continue;
            }
            AdapterResult r = adapter.execute(m, taskInput);
            if (r == null || !r.ok() || !r.verified() || UniversalDiscoveryEngine.containsUnsafeContent(r.output())) {
                registry.recordMeasuredOutcome(m.id(), false, r != null ? r.latencyMs() : 0L);
                failures.add(Map.of("provider_id", m.id(), "status", r != null ? r.status() : "null_result"));
                continue;
            }
            registry.recordMeasuredOutcome(m.id(), true, r.latencyMs());
            verifiedResponses.add(Map.of("provider_id", m.id(), "output", r.output(), "latency_ms", r.latencyMs()));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", !verifiedResponses.isEmpty());
        out.put("status", verifiedResponses.isEmpty() ? "consolidation_failed" : "consolidated");
        out.put("verified_responses", verifiedResponses);
        out.put("failures", failures);
        return out;
    }
}
