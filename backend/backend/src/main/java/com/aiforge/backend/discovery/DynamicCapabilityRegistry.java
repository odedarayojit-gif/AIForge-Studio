package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Provider-independent Dynamic Capability Registry supporting durable PostgreSQL persistence
 * (DiscoveredProviderRepository + UserProviderConnectionRepository) as well as isolated
 * in-memory operation for unit tests.
 */
@Service
public class DynamicCapabilityRegistry {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, CapabilityManifest> memoryManifests = new ConcurrentHashMap<>();
    private final Map<String, UserProviderConnection> memoryConnections = new ConcurrentHashMap<>();

    private DiscoveredProviderRepository providerRepository;
    private UserProviderConnectionRepository connectionRepository;

    public DynamicCapabilityRegistry() {
    }

    @Autowired
    public DynamicCapabilityRegistry(
            @Autowired(required = false) DiscoveredProviderRepository providerRepository,
            @Autowired(required = false) UserProviderConnectionRepository connectionRepository
    ) {
        this.providerRepository = providerRepository;
        this.connectionRepository = connectionRepository;
    }

    public CapabilityManifest registerOrUpdate(CapabilityManifest manifest) {
        return registerOrUpdate(manifest, null, null, null);
    }

    public CapabilityManifest registerOrUpdate(
            CapabilityManifest manifest,
            List<String> sourceUrls,
            String sourceProvenance,
            Boolean pricingVerified
    ) {
        Objects.requireNonNull(manifest, "manifest must not be null");
        String key = normalizeId(manifest.id());
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Manifest id must not be blank");
        }
        Instant now = Instant.now();
        CapabilityManifest normalized = new CapabilityManifest(
                key,
                manifest.name(),
                manifest.vendor(),
                manifest.officialDomain(),
                manifest.category(),
                manifest.capabilities() == null ? Set.of() : Set.copyOf(manifest.capabilities()),
                manifest.integrationMechanisms() == null ? List.of() : List.copyOf(manifest.integrationMechanisms()),
                manifest.authRequirement(),
                manifest.pricingSummary() == null || manifest.pricingSummary().isBlank() ? "unverified" : manifest.pricingSummary(),
                manifest.trustLevel() == null ? TrustLevel.UNTRUSTED : manifest.trustLevel(),
                manifest.lifecycleState() == null ? DiscoveryLifecycleState.DISCOVERED : manifest.lifecycleState(),
                manifest.lastVerifiedAt() == null ? now : manifest.lastVerifiedAt(),
                Math.max(0L, manifest.averageLatencyMs()),
                Math.max(0.0, Math.min(1.0, manifest.reliabilityScore())),
                manifest.adapterId()
        );

        if (providerRepository != null) {
            DiscoveredProvider entity = providerRepository.findById(key).orElseGet(DiscoveredProvider::new);
            entity.setProviderId(key);
            entity.setName(normalized.name());
            entity.setVendor(normalized.vendor());
            entity.setOfficialDomain(normalized.officialDomain() == null ? "" : normalized.officialDomain());
            if (sourceUrls != null) {
                entity.setSourceUrlsJson(toJson(sourceUrls));
            } else if (entity.getSourceUrlsJson() == null) {
                entity.setSourceUrlsJson("[]");
            }
            if (sourceProvenance != null && !sourceProvenance.isBlank()) {
                entity.setSourceProvenance(sourceProvenance);
            } else if (entity.getSourceProvenance() == null || entity.getSourceProvenance().isBlank()) {
                entity.setSourceProvenance("manual");
            }
            entity.setCategory(normalized.category());
            entity.setCapabilitiesJson(toJson(normalized.capabilities()));
            entity.setMechanismsJson(toJson(normalized.integrationMechanisms().stream().map(Enum::name).toList()));
            entity.setAuthRequirement(normalized.authRequirement());
            entity.setAdapterId(normalized.adapterId());
            entity.setTrustLevel(normalized.trustLevel());
            entity.setLifecycleState(normalized.lifecycleState());
            entity.setPricingSummary(normalized.pricingSummary());
            if (pricingVerified != null) {
                entity.setPricingVerified(pricingVerified);
            }
            entity.setAverageLatencyMs(normalized.averageLatencyMs());
            entity.setReliabilityScore(normalized.reliabilityScore());
            if (entity.getDiscoveredAt() == null) {
                entity.setDiscoveredAt(now);
            }
            entity.setLastVerifiedAt(normalized.lastVerifiedAt());
            entity.setUpdatedAt(now);
            providerRepository.save(entity);
        }

        memoryManifests.put(key, normalized);
        return normalized;
    }

    public Optional<CapabilityManifest> findById(String id) {
        String key = normalizeId(id);
        if (key.isEmpty()) return Optional.empty();
        if (providerRepository != null) {
            Optional<DiscoveredProvider> db = providerRepository.findById(key);
            if (db.isPresent()) {
                CapabilityManifest m = fromEntity(db.get());
                memoryManifests.put(key, m);
                return Optional.of(m);
            }
        }
        return Optional.ofNullable(memoryManifests.get(key));
    }

    public List<CapabilityManifest> listAll() {
        if (providerRepository != null) {
            return providerRepository.findAll().stream()
                    .map(this::fromEntity)
                    .sorted(Comparator.comparing(CapabilityManifest::id))
                    .toList();
        }
        return memoryManifests.values().stream()
                .sorted(Comparator.comparing(CapabilityManifest::id))
                .toList();
    }

    public List<CapabilityManifest> findEligibleForCapability(String capability) {
        String target = normalizeId(capability);
        if (target.isEmpty()) {
            return List.of();
        }
        return listAll().stream()
                .filter(m -> m.lifecycleState() == DiscoveryLifecycleState.SUPPORTED
                        || m.lifecycleState() == DiscoveryLifecycleState.CONNECTED)
                .filter(m -> m.trustLevel() != TrustLevel.UNTRUSTED)
                .filter(m -> m.capabilities().stream().anyMatch(c -> normalizeId(c).equals(target)))
                .sorted(Comparator
                        .comparingInt((CapabilityManifest m) -> m.lifecycleState() == DiscoveryLifecycleState.CONNECTED ? 0 : 1)
                        .thenComparing(Comparator.comparingDouble(CapabilityManifest::reliabilityScore).reversed())
                        .thenComparingLong(CapabilityManifest::averageLatencyMs))
                .toList();
    }

    public Optional<CapabilityManifest> updateLifecycleState(String id, DiscoveryLifecycleState nextState) {
        return findById(id).map(existing -> registerOrUpdate(existing.withLifecycleState(nextState, Instant.now())));
    }

    public Optional<CapabilityManifest> recordMeasuredOutcome(String id, boolean success, long latencyMs) {
        return findById(id).map(existing -> registerOrUpdate(existing.withMeasuredOutcome(success, latencyMs)));
    }

    public UserProviderConnection upsertUserConnection(
            User user,
            String providerId,
            String status,
            String mechanism,
            String lastError
    ) {
        String cleanProvider = normalizeId(providerId);
        Instant now = Instant.now();
        String key = user.getId() + ":" + cleanProvider;
        UserProviderConnection conn = connectionRepository != null
                ? connectionRepository.findByUser_IdAndProviderId(user.getId(), cleanProvider).orElseGet(UserProviderConnection::new)
                : memoryConnections.getOrDefault(key, new UserProviderConnection());
        if (conn.getConnectionId() == null) {
            conn.setConnectionId(UUID.randomUUID().toString());
        }
        conn.setUser(user);
        conn.setProviderId(cleanProvider);
        conn.setConnectionStatus(status);
        if (mechanism != null) {
            conn.setAuthorizedMechanism(mechanism);
        }
        conn.setLastError(lastError);
        if ("CONNECTED".equals(status) && conn.getAuthorizedAt() == null) {
            conn.setAuthorizedAt(now);
        }
        conn.setLastCheckedAt(now);
        conn.setUpdatedAt(now);
        if (connectionRepository != null) {
            connectionRepository.save(conn);
        }
        memoryConnections.put(key, conn);
        return conn;
    }

    public Optional<UserProviderConnection> getUserConnection(Long userId, String providerId) {
        if (userId == null) return Optional.empty();
        String cleanProvider = normalizeId(providerId);
        if (connectionRepository != null) {
            return connectionRepository.findByUser_IdAndProviderId(userId, cleanProvider);
        }
        return Optional.ofNullable(memoryConnections.get(userId + ":" + cleanProvider));
    }

    public List<Map<String, Object>> listForUser(Long userId) {
        List<CapabilityManifest> all = listAll();
        List<Map<String, Object>> out = new ArrayList<>();
        for (CapabilityManifest m : all) {
            UserProviderConnection conn = getUserConnection(userId, m.id()).orElse(null);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", m.id());
            item.put("name", m.name());
            item.put("vendor", m.vendor());
            item.put("official_domain", m.officialDomain());
            item.put("category", m.category());
            item.put("capabilities", m.capabilities());
            item.put("integration_mechanisms", m.integrationMechanisms());
            item.put("auth_requirement", m.authRequirement());
            item.put("pricing_summary", m.pricingSummary());
            item.put("trust_level", m.trustLevel().name());
            item.put("lifecycle_state", m.lifecycleState().name());
            item.put("adapter_id", m.adapterId());
            item.put("last_verified_at", m.lastVerifiedAt().toString());
            item.put("average_latency_ms", m.averageLatencyMs());
            item.put("reliability_score", m.reliabilityScore());
            String connStatus = conn != null ? conn.getConnectionStatus() : "DISCONNECTED";
            String authStatus = switch (connStatus) {
                case "CONNECTED" -> "AUTHENTICATION_VERIFIED";
                case "STALE_SESSION" -> "STALE_SESSION";
                case "AUTH_REQUIRED" -> "AUTH_REQUIRED";
                case "WAITING_USER" -> "WAITING_USER";
                default -> "UNVERIFIED";
            };
            String recoveryStatus = switch (connStatus) {
                case "CONNECTED" -> "HEALTHY";
                case "STALE_SESSION" -> "AUTO_RECOVERY_MONITORING";
                case "AUTH_REQUIRED", "WAITING_USER" -> "HUMAN_ACTION_REQUIRED";
                default -> "MONITORING";
            };
            item.put("user_connection_status", connStatus);
            item.put("user_connection_error", conn != null ? conn.getLastError() : null);
            item.put("auth_status", authStatus);
            item.put("recovery_status", recoveryStatus);
            item.put("last_health_check_at",
                    conn != null && conn.getLastCheckedAt() != null
                            ? conn.getLastCheckedAt().toString()
                            : m.lastVerifiedAt().toString());
            out.add(item);
        }
        return out;
    }

    private CapabilityManifest fromEntity(DiscoveredProvider e) {
        Set<String> caps = new LinkedHashSet<>(fromJsonList(e.getCapabilitiesJson()));
        List<IntegrationMechanism> mechs = new ArrayList<>();
        for (String m : fromJsonList(e.getMechanismsJson())) {
            try {
                mechs.add(IntegrationMechanism.valueOf(m));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return new CapabilityManifest(
                e.getProviderId(),
                e.getName(),
                e.getVendor(),
                e.getOfficialDomain(),
                e.getCategory(),
                Set.copyOf(caps),
                List.copyOf(mechs),
                e.getAuthRequirement(),
                e.getPricingSummary(),
                e.getTrustLevel(),
                e.getLifecycleState(),
                e.getLastVerifiedAt(),
                e.getAverageLatencyMs(),
                e.getReliabilityScore(),
                e.getAdapterId()
        );
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<?> raw = JSON.readValue(json, List.class);
            List<String> out = new ArrayList<>();
            for (Object item : raw) {
                if (item != null) out.add(String.valueOf(item));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String normalizeId(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}
