package com.aiforge.backend.controller;

import com.aiforge.backend.service.IdePairingService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import com.aiforge.backend.security.IdePairingRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/ide")
public class IdePairingController {

    private final IdePairingService pairingService;
    private final IdePairingRateLimiter rateLimiter;

    public IdePairingController(
            IdePairingService pairingService,
            IdePairingRateLimiter rateLimiter
    ) {
        this.pairingService = pairingService;
        this.rateLimiter = rateLimiter;
    }

    // Generate pairing code from authenticated dashboard

    @PostMapping("/pairing-code")
    public PairingCodeResponse generatePairingCode(
            Authentication authentication
    ) {

        var result = pairingService.generateCode(
                authentication.getName()
        );

        return new PairingCodeResponse(
                result.code(),
                result.expiresAt()
        );
    }

    // Consume one-time pairing code from IDE adapter

    @PostMapping("/pair")
    public PairedConnectorResponse pairConnector(
            @Valid @RequestBody PairConnectorRequest request,
            HttpServletRequest httpRequest
    ) {

        String clientAddress = httpRequest.getRemoteAddr();

        if (!rateLimiter.allow(clientAddress)) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Too many pairing attempts. Please try again in 5 minutes."
            );
        }

        var result = pairingService.consumeCode(
                request.code(),
                request.connectorName(),
                request.ideType()
        );

        return new PairedConnectorResponse(
                result.connectorId(),
                result.token(),
                result.expiresAt()
        );
    }
    public record PairConnectorRequest(

            @NotBlank
            @Size(max = 64)
            String code,

            @NotBlank
            @Size(max = 120)
            String connectorName,

            @NotBlank
            @Size(max = 50)
            String ideType

    ) {
    }

    public record PairingCodeResponse(
            String code,
            Instant expiresAt
    ) {
    }

    public record PairedConnectorResponse(
            Long connectorId,
            String token,
            Instant expiresAt
    ) {
    }
}