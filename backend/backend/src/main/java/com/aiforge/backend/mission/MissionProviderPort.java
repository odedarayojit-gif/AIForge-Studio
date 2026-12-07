package com.aiforge.backend.mission;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port for discovery, prerequisite verification, and idempotent external submission
 * across real integrations and isolated test/mock providers.
 */
public interface MissionProviderPort {

    String providerId();

    String providerName();

    String category();

    Set<String> supportedOperations();

    boolean requiresAuthentication();

    boolean supportsSubmission();

    String limitations();

    default boolean isAuthenticated(Long userId, Map<String, Object> missionContext) {
        return !requiresAuthentication();
    }

    default String authenticationUrl() {
        return "";
    }

    default List<Map<String, Object>> searchOpportunities(String query, Map<String, Object> profile) {
        return List.of();
    }

    default List<Map<String, Object>> searchOpportunities(
            String query,
            Map<String, Object> profile,
            Map<String, Object> missionContext
    ) {
        return searchOpportunities(query, profile);
    }

    default Map<String, Object> checkPayoutReadiness(Long userId, Map<String, Object> missionContext) {
        return Map.of("ready", true, "required", false);
    }

    default Map<String, Object> submitApplication(
            String idempotencyKey,
            Map<String, Object> payload,
            Map<String, Object> missionContext
    ) {
        return Map.of(
                "ok", false,
                "status", "submission_unsupported",
                "message", "Provider does not support direct application submission."
        );
    }
}
