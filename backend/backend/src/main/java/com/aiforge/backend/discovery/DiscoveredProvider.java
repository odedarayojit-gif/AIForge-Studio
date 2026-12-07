package com.aiforge.backend.discovery;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(
        name = "discovered_providers",
        indexes = {
                @Index(name = "idx_discovered_providers_state", columnList = "lifecycle_state"),
                @Index(name = "idx_discovered_providers_category", columnList = "category")
        }
)
public class DiscoveredProvider {

    @Id
    @Column(name = "provider_id", nullable = false, length = 100)
    private String providerId;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false, length = 200)
    private String vendor;

    @Column(name = "official_domain", nullable = false, length = 300)
    private String officialDomain = "";

    @Column(name = "source_urls_json", nullable = false, columnDefinition = "text")
    private String sourceUrlsJson = "[]";

    @Column(name = "source_provenance", nullable = false, length = 200)
    private String sourceProvenance = "manual";

    @Column(nullable = false, length = 64)
    private String category;

    @Column(name = "capabilities_json", nullable = false, columnDefinition = "text")
    private String capabilitiesJson = "[]";

    @Column(name = "mechanisms_json", nullable = false, columnDefinition = "text")
    private String mechanismsJson = "[]";

    @Column(name = "auth_requirement", nullable = false, length = 64)
    private String authRequirement = "unknown";

    @Column(name = "adapter_id", length = 100)
    private String adapterId;

    @Enumerated(EnumType.STRING)
    @Column(name = "trust_level", nullable = false, length = 32)
    private TrustLevel trustLevel;

    @Enumerated(EnumType.STRING)
    @Column(name = "lifecycle_state", nullable = false, length = 32)
    private DiscoveryLifecycleState lifecycleState;

    @Column(name = "pricing_summary", nullable = false, length = 255)
    private String pricingSummary = "unverified";

    @Column(name = "pricing_verified", nullable = false)
    private boolean pricingVerified;

    @Column(name = "average_latency_ms", nullable = false)
    private long averageLatencyMs;

    @Column(name = "reliability_score", nullable = false)
    private double reliabilityScore = 0.5;

    @Column(name = "quality_score", nullable = false)
    private double qualityScore = 0.5;

    @Column(name = "discovered_at", nullable = false)
    private Instant discoveredAt;

    @Column(name = "last_verified_at", nullable = false)
    private Instant lastVerifiedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public DiscoveredProvider() {}

    public String getProviderId() { return providerId; }
    public void setProviderId(String providerId) { this.providerId = providerId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getVendor() { return vendor; }
    public void setVendor(String vendor) { this.vendor = vendor; }
    public String getOfficialDomain() { return officialDomain; }
    public void setOfficialDomain(String officialDomain) { this.officialDomain = officialDomain; }
    public String getSourceUrlsJson() { return sourceUrlsJson; }
    public void setSourceUrlsJson(String sourceUrlsJson) { this.sourceUrlsJson = sourceUrlsJson; }
    public String getSourceProvenance() { return sourceProvenance; }
    public void setSourceProvenance(String sourceProvenance) { this.sourceProvenance = sourceProvenance; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getCapabilitiesJson() { return capabilitiesJson; }
    public void setCapabilitiesJson(String capabilitiesJson) { this.capabilitiesJson = capabilitiesJson; }
    public String getMechanismsJson() { return mechanismsJson; }
    public void setMechanismsJson(String mechanismsJson) { this.mechanismsJson = mechanismsJson; }
    public String getAuthRequirement() { return authRequirement; }
    public void setAuthRequirement(String authRequirement) { this.authRequirement = authRequirement; }
    public String getAdapterId() { return adapterId; }
    public void setAdapterId(String adapterId) { this.adapterId = adapterId; }
    public TrustLevel getTrustLevel() { return trustLevel; }
    public void setTrustLevel(TrustLevel trustLevel) { this.trustLevel = trustLevel; }
    public DiscoveryLifecycleState getLifecycleState() { return lifecycleState; }
    public void setLifecycleState(DiscoveryLifecycleState lifecycleState) { this.lifecycleState = lifecycleState; }
    public String getPricingSummary() { return pricingSummary; }
    public void setPricingSummary(String pricingSummary) { this.pricingSummary = pricingSummary; }
    public boolean isPricingVerified() { return pricingVerified; }
    public void setPricingVerified(boolean pricingVerified) { this.pricingVerified = pricingVerified; }
    public long getAverageLatencyMs() { return averageLatencyMs; }
    public void setAverageLatencyMs(long averageLatencyMs) { this.averageLatencyMs = averageLatencyMs; }
    public double getReliabilityScore() { return reliabilityScore; }
    public void setReliabilityScore(double reliabilityScore) { this.reliabilityScore = reliabilityScore; }
    public double getQualityScore() { return qualityScore; }
    public void setQualityScore(double qualityScore) { this.qualityScore = qualityScore; }
    public Instant getDiscoveredAt() { return discoveredAt; }
    public void setDiscoveredAt(Instant discoveredAt) { this.discoveredAt = discoveredAt; }
    public Instant getLastVerifiedAt() { return lastVerifiedAt; }
    public void setLastVerifiedAt(Instant lastVerifiedAt) { this.lastVerifiedAt = lastVerifiedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
