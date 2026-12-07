package com.aiforge.backend.mission;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.WorkspaceSessionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/missions")
public class MissionController {

    private final MissionOrchestratorService orchestrator;
    private final UserRepository userRepository;

    @Autowired(required = false)
    private WorkspaceSessionService workspaceSessionService;

    public MissionController(MissionOrchestratorService orchestrator, UserRepository userRepository) {
        this.orchestrator = orchestrator;
        this.userRepository = userRepository;
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startMission(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) StartMissionRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request == null || request.goal() == null || request.goal().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_goal", "message", "Mission goal is required."));
        }
        if (request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        return ResponseEntity.ok(orchestrator.startOrGetMission(
                user,
                request.goal(),
                request.category(),
                request.projectId(),
                request.workspaceSessionId(),
                request.idempotencyKey(),
                request.profile(),
                request.deadlineSeconds(),
                request.autoAdvance() == null || request.autoAdvance()
        ));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listMissions(@AuthenticationPrincipal UserDetails principal) {
        return ResponseEntity.ok(orchestrator.listMissions(getAuthenticatedUser(principal)));
    }

    @GetMapping("/capabilities")
    public ResponseEntity<Map<String, Object>> capabilities(@AuthenticationPrincipal UserDetails principal) {
        User user = getAuthenticatedUser(principal);
        return ResponseEntity.ok(Map.of("ok", true, "capabilities", orchestrator.getCapabilityRegistry(user)));
    }

    @GetMapping("/{missionId}")
    public ResponseEntity<Map<String, Object>> getMission(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId
    ) {
        return ResponseEntity.ok(orchestrator.getMission(getAuthenticatedUser(principal), missionId));
    }

    @PostMapping("/{missionId}/advance")
    public ResponseEntity<Map<String, Object>> advanceMission(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId
    ) {
        return ResponseEntity.ok(orchestrator.advanceMission(getAuthenticatedUser(principal), missionId));
    }

    @PostMapping("/{missionId}/pause")
    public ResponseEntity<Map<String, Object>> pauseMission(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId
    ) {
        return ResponseEntity.ok(orchestrator.pauseMission(getAuthenticatedUser(principal), missionId));
    }

    @PostMapping("/{missionId}/resume")
    public ResponseEntity<Map<String, Object>> resumeMission(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId
    ) {
        return ResponseEntity.ok(orchestrator.resumeMission(getAuthenticatedUser(principal), missionId));
    }

    @PostMapping("/{missionId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelMission(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId
    ) {
        return ResponseEntity.ok(orchestrator.cancelMission(getAuthenticatedUser(principal), missionId));
    }

    @PostMapping("/{missionId}/respond")
    public ResponseEntity<Map<String, Object>> respondToBlocker(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId,
            @RequestBody(required = false) RespondBlockerRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        return ResponseEntity.ok(orchestrator.respondToBlocker(
                user,
                missionId,
                request != null ? request.blockerCode() : null,
                request != null ? request.inputs() : null,
                request != null && Boolean.TRUE.equals(request.confirmedExternalAction()),
                request != null ? request.maskedAccount() : null
        ));
    }

    @PostMapping("/{missionId}/approve-submission")
    public ResponseEntity<Map<String, Object>> approveSubmission(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String missionId,
            @RequestBody(required = false) ApproveSubmissionRequest request
    ) {
        if (request == null || request.approvalId() == null || request.expectedPayloadHash() == null) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_request", "message", "approvalId and expectedPayloadHash are required."));
        }
        return ResponseEntity.ok(orchestrator.approveAndSubmit(
                getAuthenticatedUser(principal),
                missionId,
                request.approvalId(),
                request.expectedPayloadHash(),
                request.note()
        ));
    }

    @PostMapping("/voice-command")
    public ResponseEntity<Map<String, Object>> voiceCommand(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) VoiceCommandRequest request
    ) {
        return ResponseEntity.ok(orchestrator.handleVoiceCommand(
                getAuthenticatedUser(principal),
                request != null ? request.command() : "",
                request != null ? request.missionId() : null
        ));
    }

    private void validateWorkspaceSession(Long userId, String workspaceSessionId) {
        if (workspaceSessionService == null || !workspaceSessionService.isSessionActiveForUser(userId, workspaceSessionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "workspace_session_required");
        }
    }

    private User getAuthenticatedUser(UserDetails principal) {
        if (principal == null || principal.getUsername() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        return userRepository.findByEmail(principal.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found."));
    }

    public record StartMissionRequest(
            String goal,
            String category,
            Long projectId,
            String workspaceSessionId,
            String idempotencyKey,
            Map<String, Object> profile,
            Integer deadlineSeconds,
            Boolean autoAdvance
    ) {}

    public record RespondBlockerRequest(
            String blockerCode,
            Map<String, Object> inputs,
            Boolean confirmedExternalAction,
            String maskedAccount
    ) {}

    public record ApproveSubmissionRequest(
            String approvalId,
            String expectedPayloadHash,
            String note
    ) {}

    public record VoiceCommandRequest(
            String command,
            String missionId
    ) {}
}
