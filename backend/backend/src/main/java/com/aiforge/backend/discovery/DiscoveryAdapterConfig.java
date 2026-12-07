package com.aiforge.backend.discovery;

import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;

/**
 * Registers provider-neutral execution adapters into {@link CapabilityRouterService}.
 */
@Configuration
public class DiscoveryAdapterConfig {

    private final CapabilityRouterService routerService;

    public DiscoveryAdapterConfig(CapabilityRouterService routerService) {
        this.routerService = routerService;
    }

    @PostConstruct
    public void registerDefaultAdapters() {
        routerService.registerAdapter(
                AuthenticatedBrowserBridgeAdapter.ADAPTER_ID,
                new AuthenticatedBrowserBridgeAdapter()
        );
    }
}
