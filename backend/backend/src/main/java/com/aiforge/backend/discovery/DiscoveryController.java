package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/discovery")
public class DiscoveryController {

    private final DynamicCapabilityRegistry registry;
    private final UniversalDiscoveryEngine discoveryEngine;
    private final CapabilityRouterService routerService;
    private final UserRepository userRepository;

    @Autowired(required = false)
    private AutonomousProviderOnboardingService onboardingService;

    public DiscoveryController(
            DynamicCapabilityRegistry registry,
            UniversalDiscoveryEngine discoveryEngine,
            CapabilityRouterService routerService,
            UserRepository userRepository
    ) {
        this.registry = registry;
        this.discoveryEngine = discoveryEngine;
        this.routerService = routerService;
        this.userRepository = userRepository;
    }

    @GetMapping("/registry")
    public List<Map<String, Object>> listRegistry(@AuthenticationPrincipal UserDetails principal) {
        User user = getAuthenticatedUser(principal);
        if (onboardingService != null) {
            onboardingService.onUserAuthenticated(user);
        }
        return registry.listForUser(user.getId());
    }

    @PostMapping("/discover")
    public Map<String, Object> discover(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody DiscoverRequest request
    ) {
        getAuthenticatedUser(principal);
        return discoveryEngine.discoverCandidate(
                request.id(),
                request.name(),
                request.vendor(),
                request.officialDomain(),
                request.sourceUrls() == null ? List.of() : request.sourceUrls(),
                request.sourceProvenance() == null ? "manual" : request.sourceProvenance(),
                request.category(),
                request.capabilities(),
                request.mechanisms(),
                request.authRequirement(),
                request.pricingSummary(),
                Boolean.TRUE.equals(request.pricingVerified())
        );
    }

    @PostMapping("/evaluate/{id}")
    public Map<String, Object> evaluate(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String id,
            @RequestBody EvaluateRequest request
    ) {
        getAuthenticatedUser(principal);
        return discoveryEngine.evaluateCandidate(id, request.officialVendorVerified(), request.adapterId());
    }

    @PostMapping("/connect/{id}")
    public Map<String, Object> connect(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String id
    ) {
        return discoveryEngine.authorizeConnection(getAuthenticatedUser(principal), id);
    }

    @PostMapping("/disconnect/{id}")
    public Map<String, Object> disconnect(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String id
    ) {
        return discoveryEngine.disconnectUserConnection(getAuthenticatedUser(principal), id);
    }

    @PostMapping("/deprecate/{id}")
    public Map<String, Object> deprecate(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String id
    ) {
        getAuthenticatedUser(principal);
        return discoveryEngine.deprecateCandidate(id);
    }

    @PostMapping("/route")
    public Map<String, Object> route(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody RouteRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        return routerService.routeAndExecuteForUser(user, request.requiredCapability(), request.taskInput());
    }

    @PostMapping("/consolidate")
    public Map<String, Object> consolidate(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody RouteRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        return routerService.consolidateMultiProvider(user, request.requiredCapability(), request.taskInput(), 3);
    }

    private User getAuthenticatedUser(UserDetails principal) {
        if (principal == null || principal.getUsername() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        return userRepository.findByEmail(principal.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authenticated user not found."));
    }

    public record DiscoverRequest(
            @NotBlank String id,
            @NotBlank String name,
            @NotBlank String vendor,
            String officialDomain,
            List<String> sourceUrls,
            String sourceProvenance,
            String category,
            Set<String> capabilities,
            List<IntegrationMechanism> mechanisms,
            String authRequirement,
            String pricingSummary,
            Boolean pricingVerified
    ) {}

    public record EvaluateRequest(
            boolean officialVendorVerified,
            String adapterId
    ) {}

    public record RouteRequest(
            @NotBlank String requiredCapability,
            @NotBlank String taskInput
    ) {}
}
