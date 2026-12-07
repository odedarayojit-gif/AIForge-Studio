package com.aiforge.backend.discovery;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Provider-independent capability manifest. Never stores account secrets or raw credentials.
 */
public record CapabilityManifest(
        String id,
        String name,
        String vendor,
        String officialDomain,
        String category,
        Set<String> capabilities,
        List<IntegrationMechanism> integrationMechanisms,
        String authRequirement,
        String pricingSummary,
        TrustLevel trustLevel,
        DiscoveryLifecycleState lifecycleState,
        Instant lastVerifiedAt,
        long averageLatencyMs,
        double reliabilityScore,
        String adapterId
) {
    public CapabilityManifest withLifecycleState(DiscoveryLifecycleState nextState, Instant verifiedAt) {
        return new CapabilityManifest(
                id, name, vendor, officialDomain, category,
                capabilities, integrationMechanisms, authRequirement, pricingSummary,
                trustLevel, nextState, verifiedAt != null ? verifiedAt : lastVerifiedAt,
                averageLatencyMs, reliabilityScore, adapterId
        );
    }

    public CapabilityManifest withTrustAndState(TrustLevel nextTrust, DiscoveryLifecycleState nextState, Instant verifiedAt) {
        return new CapabilityManifest(
                id, name, vendor, officialDomain, category,
                capabilities, integrationMechanisms, authRequirement, pricingSummary,
                nextTrust, nextState, verifiedAt != null ? verifiedAt : lastVerifiedAt,
                averageLatencyMs, reliabilityScore, adapterId
        );
    }

    public CapabilityManifest withMeasuredOutcome(boolean success, long latencyMs) {
        double nextReliability = Math.max(0.0, Math.min(1.0, (reliabilityScore * 0.7) + (success ? 0.3 : 0.0)));
        long nextLatency = averageLatencyMs <= 0 ? latencyMs : Math.round((averageLatencyMs * 0.7) + (latencyMs * 0.3));
        return new CapabilityManifest(
                id, name, vendor, officialDomain, category,
                capabilities, integrationMechanisms, authRequirement, pricingSummary,
                trustLevel, lifecycleState, Instant.now(),
                nextLatency, nextReliability, adapterId
        );
    }
}
