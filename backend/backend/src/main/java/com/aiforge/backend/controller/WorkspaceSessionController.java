package com.aiforge.backend.controller;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AutonomyMode;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.AutonomyClassificationService;
import com.aiforge.backend.service.EngineeringPolicyService;
import com.aiforge.backend.service.WorkspaceSessionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/workspace")
public class WorkspaceSessionController {

    private static final Set<String> TERMINAL_STATUSES = Set.of("completed", "failed", "cancelled");

    private final WorkspaceSessionService workspaceSessionService;
    private final AutonomyClassificationService autonomyClassificationService;
    private final UserRepository userRepository;
    private final AgentTaskRepository taskRepository;

    @Autowired(required = false)
    private EngineeringPolicyService engineeringPolicyService;

    public WorkspaceSessionController(
            WorkspaceSessionService workspaceSessionService,
            AutonomyClassificationService autonomyClassificationService,
            UserRepository userRepository,
            AgentTaskRepository taskRepository
    ) {
        this.workspaceSessionService = workspaceSessionService;
        this.autonomyClassificationService = autonomyClassificationService;
        this.userRepository = userRepository;
        this.taskRepository = taskRepository;
    }

    private User getAuthenticatedUser(UserDetails principal) {
        if (principal == null || principal.getUsername() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }
        return userRepository.findByEmail(principal.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found"));
    }

    @GetMapping("/autonomy")
    public Map<String, Object> getAutonomyPolicy(@AuthenticationPrincipal UserDetails principal) {
        getAuthenticatedUser(principal);
        AutonomyMode mode = autonomyClassificationService.getDefaultMode();
        return Map.of(
                "ok", true,
                "mode", mode.name(),
                "default_mode", mode.name()
        );
    }

    @PostMapping("/autonomy/classify")
    public Map<String, Object> classifyAction(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody ClassifyActionRequest request
    ) {
        getAuthenticatedUser(principal);
        var policy = (engineeringPolicyService != null && request.taskId() != null && !request.taskId().isBlank())
                ? engineeringPolicyService.findPolicyByTaskId(request.taskId()).orElse(null)
                : null;
        AutonomyClassificationService.ActionTier tier = autonomyClassificationService.classifyAction(
                autonomyClassificationService.getDefaultMode(),
                request.tool(),
                request.action(),
                policy
        );
        return Map.of(
                "ok", true,
                "mode", autonomyClassificationService.getDefaultMode().name(),
                "tier", tier.name()
        );
    }

    @PostMapping("/session/start")
    public Map<String, Object> startSession(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) SessionRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        WorkspaceSessionService.WorkspaceSession session = workspaceSessionService.createOrGetActiveSession(
                user.getId(),
                request != null ? request.sessionId() : null
        );
        return Map.of(
                "ok", true,
                "active", true,
                "session_id", session.getSessionId(),
                "expires_at", session.getExpiresAt().toString(),
                "authorized_task_count", session.getAuthorizedTaskIds().size(),
                "autonomy_mode", autonomyClassificationService.getDefaultMode().name()
        );
    }

    @PostMapping("/session/stop")
    public Map<String, Object> stopSession(
            @AuthenticationPrincipal UserDetails principal,
            @Valid @RequestBody SessionStopRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        workspaceSessionService.deactivateSession(user.getId(), request.sessionId());
        return Map.of("ok", true, "active", false, "session_id", request.sessionId());
    }

    @GetMapping("/session/status")
    public Map<String, Object> sessionStatus(
            @AuthenticationPrincipal UserDetails principal,
            @RequestParam(required = false) String sessionId
    ) {
        User user = getAuthenticatedUser(principal);
        return workspaceSessionService.getSessionStatus(user.getId(), sessionId);
    }

    @PostMapping("/session/authorize-task/{taskId}")
    public ResponseEntity<Map<String, Object>> authorizeTask(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody SessionStopRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        AgentTask task = taskRepository.findByTaskIdAndUser_Id(taskId, user.getId()).orElse(null);
        if (task == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("ok", false, "status", "task_not_found", "message", "Task not found."));
        }
        if (TERMINAL_STATUSES.contains(task.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("ok", false, "status", "terminal_task_not_authorizable", "message", "Completed, failed, or cancelled tasks cannot be authorized."));
        }
        boolean authorized = workspaceSessionService.authorizeTask(user.getId(), request.sessionId(), taskId);
        if (!authorized) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("ok", false, "status", "invalid_or_expired_session", "message", "Workspace session is inactive or expired."));
        }
        return ResponseEntity.ok(Map.of(
                "ok", true,
                "status", "task_authorized",
                "task_id", taskId,
                "session_id", request.sessionId()
        ));
    }

    @PostMapping("/session/revoke-task/{taskId}")
    public Map<String, Object> revokeTask(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String taskId,
            @Valid @RequestBody SessionStopRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        boolean revoked = workspaceSessionService.revokeTask(user.getId(), request.sessionId(), taskId);
        return Map.of("ok", true, "revoked", revoked, "task_id", taskId);
    }

    public record ClassifyActionRequest(
            @NotBlank @Size(max = 100) String tool,
            @NotBlank @Size(max = 100) String action,
            @Size(max = 64) String taskId
    ) {}

    public record SessionRequest(@Size(max = 64) String sessionId) {}

    public record SessionStopRequest(@NotBlank @Size(max = 64) String sessionId) {}
}
