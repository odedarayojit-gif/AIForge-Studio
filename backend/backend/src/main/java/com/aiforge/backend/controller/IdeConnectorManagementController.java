package com.aiforge.backend.controller;

import com.aiforge.backend.service.IdeConnectorTokenService;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import com.aiforge.backend.service.LiveIdeContextService;

@RestController
@RequestMapping("/api/v1/ide/connectors")
public class IdeConnectorManagementController {

    private final IdeConnectorTokenService tokenService;
    private final LiveIdeContextService contextService;

    public IdeConnectorManagementController(
            IdeConnectorTokenService tokenService,
            LiveIdeContextService contextService
    ) {
        this.tokenService = tokenService;
        this.contextService = contextService;
    }

    // Get all connectors belonging to logged-in user

    @GetMapping
    public List<IdeConnectorTokenService.ConnectorSummary>
    getConnectors(Authentication authentication) {

        return tokenService.listConnectors(
                authentication.getName()
        );
    }

    // Disconnect one connector belonging to logged-in user

    @DeleteMapping("/{connectorId}")
    public void disconnectConnector(
            @PathVariable Long connectorId,
            Authentication authentication
    ) {

        tokenService.disconnectConnector(
                connectorId,
                authentication.getName()
        );
        contextService.removeConnectorContext(connectorId);
    }
}