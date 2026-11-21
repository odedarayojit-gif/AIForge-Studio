package com.aiforge.backend.controller;

import com.aiforge.backend.dto.IdeContextUpdateRequest;
import com.aiforge.backend.security.IdeConnectorPrincipal;
import com.aiforge.backend.service.LiveIdeContextService;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/ide/connector")
public class LiveIdeContextController {

    private final LiveIdeContextService contextService;

    public LiveIdeContextController(
            LiveIdeContextService contextService
    ) {
        this.contextService = contextService;
    }

    @PostMapping("/context")
    public ResponseEntity<Void> updateContext(
            @Valid @RequestBody IdeContextUpdateRequest request,
            Authentication authentication
    ) {

        if (authentication == null
                || !(authentication.getPrincipal()
                instanceof IdeConnectorPrincipal principal)) {

            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "IDE connector authentication required."
            );
        }

        contextService.updateContext(
                principal,
                request
        );

        return ResponseEntity.accepted().build();
    }
}