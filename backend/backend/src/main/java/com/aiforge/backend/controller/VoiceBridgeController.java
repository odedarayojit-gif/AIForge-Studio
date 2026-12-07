
package com.aiforge.backend.controller;

import com.aiforge.backend.service.VoiceBridgeProcessService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/voice-bridge")
public class VoiceBridgeController {

    private final VoiceBridgeProcessService voiceBridgeProcessService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.service.WorkspaceSessionService workspaceSessionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.repository.UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.service.VoiceBridgeScreenFrameService screenFrameService;

    public VoiceBridgeController(
            VoiceBridgeProcessService voiceBridgeProcessService
    ) {
        this.voiceBridgeProcessService = voiceBridgeProcessService;
    }

    // =========================================
    // START VOICE ASSISTANT
    // =========================================

    @PostMapping("/start")
    public VoiceBridgeProcessService.VoiceBridgeResult start(
            HttpServletRequest request
    ) {

        String authorization =
                request.getHeader("Authorization");

        if (authorization == null ||
                !authorization.startsWith("Bearer ")) {

            return new VoiceBridgeProcessService.VoiceBridgeResult(
                    false,
                    false,
                    "Authentication token is missing."
            );
        }

        String jwt = authorization.substring(7).trim();

        return voiceBridgeProcessService.start(jwt);
    }

    // =========================================
    // STOP VOICE ASSISTANT
    // =========================================

    @PostMapping("/stop")
    public VoiceBridgeProcessService.VoiceBridgeResult stop() {

        return voiceBridgeProcessService.stop();
    }

    // =========================================
    // VOICE ASSISTANT STATUS
    // =========================================

    @GetMapping("/status")
    public Map<String, Object> status() {

        boolean running =
                voiceBridgeProcessService.isRunning();

        return Map.of(
                "running", running,
                "status", running ? "RUNNING" : "STOPPED"
        );
    }

    // =========================================
    // AUTONOMOUS WORKER LIFECYCLE CONTROLS
    // =========================================

    @PostMapping("/worker/start")
    public ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> startWorker(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) WorkerStartRequest body,
            HttpServletRequest request
    ) {
        String jwt = extractBearerToken(request);
        if (principal == null || jwt == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new VoiceBridgeProcessService.WorkerLifecycleResult(
                            false,
                            false,
                            "failed",
                            "Authentication token is missing."
                    ));
        }

        String workspaceSessionId = body != null && body.workspaceSessionId() != null
                ? body.workspaceSessionId().trim()
                : "";
        if (workspaceSessionId.isEmpty() || workspaceSessionService == null || userRepository == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new VoiceBridgeProcessService.WorkerLifecycleResult(
                            false,
                            false,
                            "workspace_session_required",
                            "An active workspaceSessionId is required to start Autonomous Worker."
                    ));
        }
        var userOpt = userRepository.findByEmail(principal.getUsername());
        if (userOpt.isEmpty() || !workspaceSessionService.isSessionActiveForUser(userOpt.get().getId(), workspaceSessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new VoiceBridgeProcessService.WorkerLifecycleResult(
                            false,
                            false,
                            "workspace_session_required",
                            "Workspace session is invalid, expired, or does not belong to the authenticated user."
                    ));
        }

        VoiceBridgeProcessService.WorkerLifecycleResult result =
                voiceBridgeProcessService.startWorker(jwt, workspaceSessionId);
        return result.success()
                ? ResponseEntity.ok(result)
                : ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(result);
    }

    public record WorkerStartRequest(String workspaceSessionId) {}

    @PostMapping("/worker/stop")
    public ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> stopWorker(
            @AuthenticationPrincipal UserDetails principal,
            HttpServletRequest request
    ) {
        if (principal == null && extractBearerToken(request) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new VoiceBridgeProcessService.WorkerLifecycleResult(
                            false,
                            false,
                            "failed",
                            "Authentication is required."
                    ));
        }

        VoiceBridgeProcessService.WorkerLifecycleResult result =
                voiceBridgeProcessService.stopWorker();
        return result.success()
                ? ResponseEntity.ok(result)
                : ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(result);
    }

    @GetMapping("/worker/status")
    public ResponseEntity<VoiceBridgeProcessService.WorkerLifecycleResult> workerStatus(
            @AuthenticationPrincipal UserDetails principal,
            HttpServletRequest request
    ) {
        if (principal == null && extractBearerToken(request) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new VoiceBridgeProcessService.WorkerLifecycleResult(
                            false,
                            false,
                            "failed",
                            "Authentication is required."
                    ));
        }

        return ResponseEntity.ok(voiceBridgeProcessService.getWorkerStatus());
    }

    private String extractBearerToken(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        String jwt = authorization.substring(7).trim();
        return jwt.isEmpty() ? null : jwt;
    }
    @PostMapping("/token")
    public Map<String, Boolean> updateToken(
            HttpServletRequest request
    ) {
        String authorization = request.getHeader("Authorization");

        if (authorization == null ||
                !authorization.startsWith("Bearer ")) {
            return Map.of("updated", false);
        }

        String jwt = authorization.substring(7).trim();

        return Map.of(
                "updated",
                voiceBridgeProcessService.updateToken(jwt)
        );
    }

    @PostMapping("/screen-frame/request")
    public ResponseEntity<Map<String, Object>> requestScreenFrame(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) ScreenFrameRequestBody body
    ) {
        com.aiforge.backend.entity.User user = resolveAuthenticatedUser(principal);
        if (user == null || screenFrameService == null || workspaceSessionService == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ok", false, "status", "unauthorized", "message", "Authentication required."));
        }
        String sessionId = resolveWorkspaceSessionId(user.getId(), body != null ? body.workspaceSessionId() : null);
        if (sessionId == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("ok", false, "status", "workspace_session_required", "message", "Active workspaceSessionId is required."));
        }
        int timeoutSeconds = body != null && body.timeoutSeconds() != null ? body.timeoutSeconds() : 8;
        String correlationId = body != null ? body.correlationId() : null;
        var res = screenFrameService.requestFrame(user.getId(), sessionId, correlationId, timeoutSeconds);
        java.util.LinkedHashMap<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("ok", res.ok());
        out.put("status", res.status());
        out.put("request_id", res.requestId());
        out.put("correlation_id", res.correlationId());
        out.put("workspace_session_id", res.workspaceSessionId());
        out.put("mime_type", res.mimeType());
        out.put("width", res.width());
        out.put("height", res.height());
        out.put("frame_base64", res.frameBase64());
        out.put("message", res.message());
        if ("workspace_session_required".equals(res.status())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(out);
        }
        return ResponseEntity.ok(out);
    }

    @GetMapping("/screen-frame/pending")
    public ResponseEntity<Map<String, Object>> pollPendingScreenFrame(
            @AuthenticationPrincipal UserDetails principal,
            @RequestParam(name = "workspaceSessionId", required = false) String workspaceSessionId
    ) {
        com.aiforge.backend.entity.User user = resolveAuthenticatedUser(principal);
        if (user == null || screenFrameService == null || workspaceSessionService == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ok", false, "status", "unauthorized", "pending", false));
        }
        if (workspaceSessionId == null || workspaceSessionId.isBlank()
                || !workspaceSessionService.isSessionActiveForUser(user.getId(), workspaceSessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("ok", false, "status", "workspace_session_required", "pending", false));
        }
        return ResponseEntity.ok(screenFrameService.pollPendingRequest(user.getId(), workspaceSessionId));
    }

    @PostMapping("/screen-frame/submit")
    public ResponseEntity<Map<String, Object>> submitScreenFrame(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) ScreenFrameSubmitBody body
    ) {
        com.aiforge.backend.entity.User user = resolveAuthenticatedUser(principal);
        if (user == null || screenFrameService == null || workspaceSessionService == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ok", false, "status", "unauthorized"));
        }
        String sessionId = body != null ? body.workspaceSessionId() : null;
        if (sessionId == null || sessionId.isBlank()
                || !workspaceSessionService.isSessionActiveForUser(user.getId(), sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("ok", false, "status", "workspace_session_required"));
        }
        Map<String, Object> res = screenFrameService.submitFrame(
                user.getId(),
                sessionId,
                body.requestId(),
                body.correlationId(),
                Boolean.TRUE.equals(body.ok()),
                body.mimeType(),
                body.width(),
                body.height(),
                body.frameBase64(),
                body.errorStatus(),
                body.errorMessage()
        );
        String status = String.valueOf(res.getOrDefault("status", ""));
        if ("forbidden_frame_request".equals(status) || "workspace_session_required".equals(status)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(res);
        }
        return ResponseEntity.ok(res);
    }

    @PostMapping("/screen-frame/ack")
    public ResponseEntity<Map<String, Object>> ackScreenFrame(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) ScreenFrameAckBody body
    ) {
        com.aiforge.backend.entity.User user = resolveAuthenticatedUser(principal);
        if (user == null || screenFrameService == null || workspaceSessionService == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("ok", false, "status", "unauthorized"));
        }
        String sessionId = resolveWorkspaceSessionId(user.getId(), body != null ? body.workspaceSessionId() : null);
        if (sessionId == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("ok", false, "status", "workspace_session_required"));
        }
        return ResponseEntity.ok(screenFrameService.ackDelivery(
                user.getId(),
                sessionId,
                body != null ? body.requestId() : null,
                body != null ? body.correlationId() : null,
                body != null && Boolean.TRUE.equals(body.delivered())
        ));
    }

    private com.aiforge.backend.entity.User resolveAuthenticatedUser(UserDetails principal) {
        if (principal == null || principal.getUsername() == null || userRepository == null) {
            return null;
        }
        return userRepository.findByEmail(principal.getUsername()).orElse(null);
    }

    private String resolveWorkspaceSessionId(Long userId, String requestedSessionId) {
        if (userId == null || workspaceSessionService == null) {
            return null;
        }
        if (requestedSessionId != null && !requestedSessionId.isBlank()) {
            return workspaceSessionService.isSessionActiveForUser(userId, requestedSessionId)
                    ? requestedSessionId.trim()
                    : null;
        }
        return workspaceSessionService.getActiveSessionForUser(userId)
                .map(com.aiforge.backend.service.WorkspaceSessionService.WorkspaceSession::getSessionId)
                .orElse(null);
    }

    public record ScreenFrameRequestBody(String workspaceSessionId, String correlationId, Integer timeoutSeconds) {}

    public record ScreenFrameSubmitBody(
            String workspaceSessionId,
            String requestId,
            String correlationId,
            Boolean ok,
            String mimeType,
            Integer width,
            Integer height,
            String frameBase64,
            String errorStatus,
            String errorMessage
    ) {}

    public record ScreenFrameAckBody(
            String workspaceSessionId,
            String requestId,
            String correlationId,
            Boolean delivered
    ) {}
}
