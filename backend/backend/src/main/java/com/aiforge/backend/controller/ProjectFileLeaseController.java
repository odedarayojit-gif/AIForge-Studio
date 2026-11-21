package com.aiforge.backend.controller;

import com.aiforge.backend.dto.FileLeaseAcquireRequest;
import com.aiforge.backend.dto.FileLeaseReleaseRequest;
import com.aiforge.backend.dto.FileLeaseRenewRequest;
import com.aiforge.backend.dto.FileLeaseResponse;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.ProjectFileLeaseService;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/file-leases")
public class ProjectFileLeaseController {

    private final ProjectFileLeaseService fileLeaseService;
    private final UserRepository userRepository;

    public ProjectFileLeaseController(
            ProjectFileLeaseService fileLeaseService,
            UserRepository userRepository
    ) {
        this.fileLeaseService = fileLeaseService;
        this.userRepository = userRepository;
    }

    private User getAuthenticatedUser(UserDetails principal) {
        if (principal == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication required."
            );
        }

        return userRepository
                .findByEmail(principal.getUsername())
                .orElseThrow(() ->
                        new ResponseStatusException(
                                HttpStatus.UNAUTHORIZED,
                                "Authenticated user was not found."
                        )
                );
    }

    @PostMapping("/acquire")
    public ResponseEntity<FileLeaseResponse> acquireLeases(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable("projectId") Long projectId,
            @Valid @RequestBody FileLeaseAcquireRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        FileLeaseResponse response = fileLeaseService.acquireLeases(user, projectId, request);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/renew")
    public ResponseEntity<FileLeaseResponse> renewLeases(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable("projectId") Long projectId,
            @Valid @RequestBody FileLeaseRenewRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        FileLeaseResponse response = fileLeaseService.renewLeases(user, projectId, request);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/release")
    public ResponseEntity<FileLeaseResponse> releaseLeases(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable("projectId") Long projectId,
            @Valid @RequestBody FileLeaseReleaseRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        FileLeaseResponse response = fileLeaseService.releaseLeases(user, projectId, request);
        return ResponseEntity.ok(response);
    }
}
