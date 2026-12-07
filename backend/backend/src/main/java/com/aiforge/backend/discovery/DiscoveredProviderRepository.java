package com.aiforge.backend.discovery;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DiscoveredProviderRepository extends JpaRepository<DiscoveredProvider, String> {
    List<DiscoveredProvider> findByLifecycleStateOrderByProviderIdAsc(DiscoveryLifecycleState state);
}
