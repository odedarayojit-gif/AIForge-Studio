
package com.aiforge.backend.controller;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.AgentTaskService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;

@RestController
@RequestMapping("/api/v1/agent-tasks")
public class AgentTaskController {

    private final AgentTaskService taskService;
    private final UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.service.EngineeringPolicyService engineeringPolicyService;

    public AgentTaskController(
            AgentTaskService taskService,
            UserRepository userRepository
    ) {
        this.taskService = taskService;
        this.userRepository = userRepository;
    }

    // START TASK

    @PostMapping
    public Map<String, Object> startTask(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody StartTaskRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.startTask(
                user,
                request.goal(),
                request.projectId(),
                request.conversationId(),
                Boolean.TRUE.equals(request.linkConversation()),
                request.taskType(),
                request.parentTaskId(),
                request.dependsOnTaskIds(),
                request.executionStageJson(),
                request.engineeringPolicy()
        );
    }

    @PutMapping("/{taskId}/engineering-policy")
    public Map<String, Object> updateEngineeringPolicy(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody com.aiforge.backend.dto.EngineeringPolicyRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (engineeringPolicyService == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "EngineeringPolicyService unavailable"
            );
        }
        var updated = engineeringPolicyService.updatePolicyByUserBeforeExecution(user, taskId, request);
        return Map.of("ok", true, "engineering_policy", engineeringPolicyService.toPolicyMap(updated));
    }

    @PostMapping("/{taskId}/dependencies")
    public Map<String, Object> updateDependencies(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody UpdateDependenciesRequest request
    ) {
        return taskService.updateTaskDependencies(
                getAuthenticatedUser(principal),
                taskId,
                request.dependsOnTaskIds()
        );
    }

    // INSPECT ACTIVE TASK AND HISTORY

    @GetMapping("/state")
    public Map<String, Object> inspect(
            @AuthenticationPrincipal UserDetails principal,
            @RequestParam(defaultValue = "10") int historyLimit
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.inspect(
                user,
                historyLimit
        );
    }


    // Read one task by ID. The repository lookup is always scoped to the
    // authenticated owner, so another user's task cannot be inspected.
    @GetMapping("/{taskId}")
    public Map<String, Object> getTask(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId
    ) {
        return taskService.getTask(
                getAuthenticatedUser(principal),
                taskId
        );
    }

    // =========================================
    // WORKER: CLAIM NEXT TASK
    // =========================================

    @PostMapping("/worker/claim")
    public org.springframework.http.ResponseEntity<Map<String, Object>> claimTask(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody WorkerLeaseRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        Map<String, Object> result = taskService.claimNextTask(
                user,
                request.workerId(),
                request.leaseSeconds(),
                request.workspaceSessionId()
        );
        if (!Boolean.TRUE.equals(result.get("ok"))
                && "workspace_session_required".equals(result.get("status"))) {
            return org.springframework.http.ResponseEntity.status(HttpStatus.FORBIDDEN).body(result);
        }
        return org.springframework.http.ResponseEntity.ok(result);
    }

    // =========================================
    // WORKER: HEARTBEAT
    // =========================================

    @PatchMapping("/{taskId}/worker/heartbeat")
    public Map<String, Object> heartbeatTask(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerLeaseRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.heartbeatTask(
                user,
                taskId,
                request.workerId(),
                request.leaseSeconds()
        );
    }

    // =========================================
    // WORKER: RELEASE LEASE
    // =========================================

    @PostMapping("/{taskId}/worker/release")
    public Map<String, Object> releaseTask(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerReleaseRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.releaseTask(
                user,
                taskId,
                request.workerId()
        );
    }

    public record WorkerLeaseRequest(

            @NotBlank
            @Size(max = 100)
            String workerId,

            @Min(15)
            @Max(300)
            long leaseSeconds,

            @Size(max = 64)
            String workspaceSessionId

    ) {
        public WorkerLeaseRequest(String workerId, long leaseSeconds) {
            this(workerId, leaseSeconds, null);
        }
    }

    public record WorkerReleaseRequest(

            @NotBlank
            @Size(max = 100)
            String workerId

    ) {}

    // WORKER STEP UPDATE

    @PatchMapping("/{taskId}/worker/step")
    public Map<String, Object> workerStep(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerStepRequest request
    ) {
        return taskService.setWorkerCurrentStep(
                getAuthenticatedUser(principal),
                taskId,
                request.workerId(),
                request.step(),
                request.description()
        );
    }

// WORKER ACTION RECORDING

    @PostMapping("/{taskId}/worker/actions")
    public Map<String, Object> workerAction(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerActionRequest request
    ) {
        return taskService.recordWorkerAction(
                getAuthenticatedUser(principal),
                taskId,
                request.workerId(),
                request.tool(),
                request.action(),
                request.result(),
                request.idempotencyKey(),
                request.executionState(),
                request.target()
        );
    }

// WORKER STATUS UPDATE

    @PatchMapping("/{taskId}/worker/status")
    public Map<String, Object> workerStatus(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerStatusRequest request
    ) {
        return taskService.setWorkerStatus(
                getAuthenticatedUser(principal),
                taskId,
                request.workerId(),
                request.status()
        );
    }

// WORKER TASK COMPLETION

    @PostMapping("/{taskId}/worker/finish")
    public Map<String, Object> workerFinish(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerFinishRequest request
    ) {
        return taskService.finishWorkerTask(
                getAuthenticatedUser(principal),
                taskId,
                request.workerId(),
                request.status()
        );
    }

    // Resume one explicitly selected task.
    @PostMapping("/resume/{taskId}")
    public Map<String, Object> resumeTaskById(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId
    ) {
        return taskService.resumeTask(
                getAuthenticatedUser(principal),
                taskId
        );
    }


    @PostMapping("/{taskId}/retry-proposal")
    public org.springframework.http.ResponseEntity<Map<String, Object>> retryEngineeringProposal(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody(required = false) RetryProposalRequest request
    ) {
        Map<String, Object> result = new java.util.LinkedHashMap<>(
                taskService.retryEngineeringProposalFromFailure(
                        getAuthenticatedUser(principal),
                        taskId,
                        request != null ? request.reason() : null,
                        request != null ? request.idempotencyKey() : null,
                        request != null ? request.expectedPolicyHash() : null
                )
        );
        Object rawStatus = result.remove("http_status");
        int code = rawStatus instanceof Number n ? n.intValue() : 200;
        return org.springframework.http.ResponseEntity.status(code).body(result);
    }

    @PostMapping("/{taskId}/reconcile-submission")
    public org.springframework.http.ResponseEntity<Map<String, Object>> reconcileSubmissionOutcome(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody ReconcileSubmissionRequest request
    ) {
        Map<String, Object> result = new java.util.LinkedHashMap<>(
                taskService.reconcileSubmissionOutcome(
                        getAuthenticatedUser(principal),
                        taskId,
                        request.promptHash(),
                        request.outcome(),
                        Boolean.TRUE.equals(request.reviewedConfirmation()),
                        request.browserEvidence(),
                        request.reviewNote(),
                        request.idempotencyKey()
                )
        );
        Object rawStatus = result.remove("http_status");
        int code = rawStatus instanceof Number n ? n.intValue() : 200;
        return org.springframework.http.ResponseEntity.status(code).body(result);
    }

    @PostMapping("/{taskId}/recover-legacy-response")
    public org.springframework.http.ResponseEntity<Map<String, Object>> recoverLegacyProposalResponse(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody RecoverLegacyResponseRequest request
    ) {
        Map<String, Object> result = new java.util.LinkedHashMap<>(
                taskService.recoverLegacyEngineeringProposalResponse(
                        getAuthenticatedUser(principal),
                        taskId,
                        request.rawProposalJson(),
                        Boolean.TRUE.equals(request.reviewedConfirmation()),
                        request.reviewNote(),
                        request.idempotencyKey(),
                        request.expectedPolicyHash(),
                        request.expectedFileHashes()
                )
        );
        Object rawStatus = result.remove("http_status");
        int code = rawStatus instanceof Number n ? n.intValue() : 200;
        return org.springframework.http.ResponseEntity.status(code).body(result);
    }

    // Explicit user confirmation for a CAPTCHA handoff.
    @PostMapping("/{taskId}/captcha-resume")
    public Map<String, Object> resumeAfterCaptcha(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId
    ) {
        return taskService.resumeAfterCaptcha(
                getAuthenticatedUser(principal),
                taskId
        );
    }

    @PostMapping("/{taskId}/user-response")
    public Map<String, Object> submitUserResponse(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody UserResponseRequest request
    ) {
        return taskService.submitUserResponse(
                getAuthenticatedUser(principal),
                taskId,
                request.response()
        );
    }

    // Import a user-copied response from ChatGPT or Gemini and resume
    // only a task that explicitly requested an external AI handoff.
    @PostMapping("/{taskId}/external-ai-response")
    public Map<String, Object> submitExternalAiResponse(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody ExternalAiResponseRequest request
    ) {
        return taskService.submitExternalAiResponse(
                getAuthenticatedUser(principal),
                taskId,
                request.provider(),
                request.response()
        );
    }

    // RESUME ACTIVE TASK (legacy compatibility)

    @PostMapping("/resume")
    public Map<String, Object> resumeTask(
            @AuthenticationPrincipal UserDetails principal
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.resumeTask(user);
    }

    // UPDATE CURRENT STEP

    @PatchMapping("/{taskId}/step")
    public Map<String, Object> updateStep(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody StepRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.setCurrentStep(
                user,
                taskId,
                request.description()
        );
    }

    // RECORD DESKTOP OR BROWSER ACTION

    @PostMapping("/{taskId}/actions")
    public Map<String, Object> recordAction(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody ActionRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.recordAction(
                user,
                taskId,
                request.tool(),
                request.action(),
                request.result()
        );
    }

    // UPDATE TASK STATUS

    @PatchMapping("/{taskId}/status")
    public Map<String, Object> updateStatus(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody StatusRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.setStatus(
                user,
                taskId,
                request.status()
        );
    }


    // =========================================
    // SAVE EXECUTION PLAN
    // =========================================

    @PutMapping("/{taskId}/worker/plan")
    public Map<String, Object> saveWorkerPlan(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerPlanRequest request
    ) {
        return taskService.saveWorkerExecutionPlan(
                getAuthenticatedUser(principal),
                taskId,
                request.workerId(),
                request.executionPlanJson()
        );
    }

    // =========================================
    // SAVE EXECUTION CHECKPOINT
    // =========================================

    @PutMapping("/{taskId}/worker/checkpoint")
    public Map<String, Object> saveWorkerCheckpoint(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody WorkerCheckpointRequest request
    ) {
        return taskService.saveWorkerCheckpoint(
                getAuthenticatedUser(principal),
                taskId,
                request.workerId(),
                request.checkpointJson()
        );
    }


    // COMPLETE, FAIL OR CANCEL TASK

    @PostMapping("/{taskId}/finish")
    public Map<String, Object> finishTask(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody FinishTaskRequest request
    ) {
        User user = getAuthenticatedUser(principal);

        return taskService.finishTask(
                user,
                taskId,
                request.status()
        );
    }



    // AUTHENTICATED USER RESOLUTION

    private User getAuthenticatedUser(
            UserDetails principal
    ) {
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

    // REQUEST DTOs

    public record StartTaskRequest(
            @NotBlank
            @Size(max = 5000)
            String goal,

            Long projectId,

            Long conversationId,

            Boolean linkConversation,

            @Size(max = 64)
            String taskType,

            @Size(max = 32)
            String parentTaskId,

            java.util.List<String> dependsOnTaskIds,

            @Size(max = 65536)
            String executionStageJson,

            com.aiforge.backend.dto.EngineeringPolicyRequest engineeringPolicy
    ) {
        public StartTaskRequest(
                String goal,
                Long projectId,
                Long conversationId,
                Boolean linkConversation,
                String taskType,
                String parentTaskId,
                java.util.List<String> dependsOnTaskIds,
                String executionStageJson
        ) {
            this(goal, projectId, conversationId, linkConversation, taskType, parentTaskId, dependsOnTaskIds, executionStageJson, null);
        }
    }

    public record UpdateDependenciesRequest(
            @NotNull
            java.util.List<String> dependsOnTaskIds
    ) {}

    public record StepRequest(
            @NotBlank
            @Size(max = 500)
            String description
    ) {}

    public record ActionRequest(
            @NotBlank
            @Size(max = 100)
            String tool,

            @NotBlank
            @Size(max = 100)
            String action,

            @NotNull
            Map<String, Object> result
    ) {}

    public record StatusRequest(
            @NotBlank
            String status
    ) {}

    public record FinishTaskRequest(
            @NotBlank
            String status
    ) {}

    public record ExternalAiResponseRequest(
            @NotBlank
            @Size(max = 20)
            String provider,

            @NotBlank
            @Size(max = 30000)
            String response
    ) {}

    public record UserResponseRequest(
            @NotBlank
            @Size(max = 5000)
            String response
    ) {}
    public record WorkerStepRequest(
            @NotBlank @Size(max = 100) String workerId,
            @Min(1) int step,
            @NotBlank @Size(max = 500) String description
    ) {}

    public record WorkerActionRequest(
            @NotBlank @Size(max = 100) String workerId,
            @NotBlank @Size(max = 100) String tool,
            @NotBlank @Size(max = 100) String action,
            @NotNull Map<String, Object> result,
            @Size(max = 128) String idempotencyKey,
            @Size(max = 32) String executionState,
            @Size(max = 255) String target
    ) {}

    public record WorkerStatusRequest(
            @NotBlank @Size(max = 100) String workerId,
            @NotBlank String status
    ) {}

    public record WorkerFinishRequest(
            @NotBlank @Size(max = 100) String workerId,
            @NotBlank String status
    ) {}

    public record WorkerPlanRequest(
            @NotBlank
            @Size(max = 100)
            String workerId,

            @NotBlank
            @Size(max = 65536)
            String executionPlanJson
    ) {}

    public record WorkerCheckpointRequest(
            @NotBlank
            @Size(max = 100)
            String workerId,

            @NotBlank
            @Size(max = 65536)
            String checkpointJson
    ) {}

    public record RetryProposalRequest(
            @Size(max = 500) String reason,
            @Size(max = 128) String idempotencyKey,
            @Size(max = 64) String expectedPolicyHash
    ) {}

    public record ReconcileSubmissionRequest(
            @NotBlank @Size(max = 64) String promptHash,
            @NotBlank @Size(max = 40) String outcome,
            Boolean reviewedConfirmation,
            @Size(max = 300) String browserEvidence,
            @Size(max = 300) String reviewNote,
            @Size(max = 128) String idempotencyKey
    ) {}

    public record RecoverLegacyResponseRequest(
            @NotBlank @Size(max = 32768) String rawProposalJson,
            Boolean reviewedConfirmation,
            @Size(max = 300) String reviewNote,
            @NotBlank @Size(max = 128) String idempotencyKey,
            @Size(max = 64) String expectedPolicyHash,
            Map<String, String> expectedFileHashes
    ) {}

}
