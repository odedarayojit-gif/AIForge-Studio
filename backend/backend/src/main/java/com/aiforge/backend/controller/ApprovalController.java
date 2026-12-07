package com.aiforge.backend.controller;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.ApprovalGateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/agent-tasks/{taskId}/approvals")
public class ApprovalController {

    private final ApprovalGateService approvalGateService;
    private final UserRepository userRepository;

    public ApprovalController(
            ApprovalGateService approvalGateService,
            UserRepository userRepository
    ) {
        this.approvalGateService = approvalGateService;
        this.userRepository = userRepository;
    }

    @GetMapping
    public Map<String, Object> listApprovals(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId
    ) {
        return approvalGateService.listApprovals(getAuthenticatedUser(principal), taskId);
    }

    @PostMapping
    public Map<String, Object> prepareApproval(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody PrepareApprovalRequest request
    ) {
        return approvalGateService.prepareApproval(
                getAuthenticatedUser(principal),
                taskId,
                request.actionType(),
                request.resourceOrDestination(),
                request.actionPreview(),
                request.payload(),
                request.idempotencyKey(),
                request.riskLevel(),
                request.ttlSeconds()
        );
    }

    @PostMapping("/{approvalId}/approve")
    public Map<String, Object> approve(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @PathVariable String approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request
    ) {
        rejectIfWorkerToken();
        return approvalGateService.approve(
                getAuthenticatedUser(principal),
                taskId,
                approvalId,
                request != null ? request.expectedPayloadHash() : null,
                request != null ? request.note() : null
        );
    }

    @PostMapping("/{approvalId}/reject")
    public Map<String, Object> reject(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @PathVariable String approvalId,
            @RequestBody(required = false) ApprovalDecisionRequest request
    ) {
        rejectIfWorkerToken();
        return approvalGateService.reject(
                getAuthenticatedUser(principal),
                taskId,
                approvalId,
                request != null ? request.note() : null
        );
    }

    @PostMapping("/{approvalId}/worker/begin")
    public Map<String, Object> beginExecution(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @PathVariable String approvalId,
            @Valid @RequestBody WorkerBeginExecutionRequest request
    ) {
        return approvalGateService.beginApprovedExecution(
                getAuthenticatedUser(principal),
                taskId,
                approvalId,
                request.workerId(),
                request.payloadHash()
        );
    }

    @PostMapping("/{approvalId}/worker/complete")
    public Map<String, Object> completeExecution(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @PathVariable String approvalId,
            @Valid @RequestBody WorkerCompleteExecutionRequest request
    ) {
        return approvalGateService.completeApprovedExecution(
                getAuthenticatedUser(principal),
                taskId,
                approvalId,
                request.workerId(),
                request.outcome(),
                request.detail()
        );
    }

    private void rejectIfWorkerToken() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getAuthorities() != null
                && auth.getAuthorities().stream().anyMatch(a -> "SCOPE_WORKER".equals(a.getAuthority()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "worker_cannot_approve: Worker-scoped tokens cannot approve or reject requests");
        }
    }

    private User getAuthenticatedUser(UserDetails principal) {
        if (principal == null || principal.getUsername() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        return userRepository.findByEmail(principal.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authenticated user not found."));
    }

    public record PrepareApprovalRequest(
            @NotBlank @Size(max = 100) String actionType,
            @NotBlank @Size(max = 500) String resourceOrDestination,
            @NotBlank @Size(max = 4000) String actionPreview,
            Map<String, Object> payload,
            @NotBlank @Size(max = 128) String idempotencyKey,
            String riskLevel,
            Long ttlSeconds
    ) {}

    public record ApprovalDecisionRequest(
            String expectedPayloadHash,
            @Size(max = 500) String note
    ) {}

    public record WorkerBeginExecutionRequest(
            @NotBlank @Size(max = 100) String workerId,
            @NotBlank @Size(max = 64) String payloadHash
    ) {}

    public record WorkerCompleteExecutionRequest(
            @NotBlank @Size(max = 100) String workerId,
            @NotBlank @Size(max = 32) String outcome,
            @Size(max = 300) String detail
    ) {}
}
