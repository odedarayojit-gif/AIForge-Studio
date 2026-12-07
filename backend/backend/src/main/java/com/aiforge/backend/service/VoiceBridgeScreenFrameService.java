package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ephemeral, authenticated, session-bound on-demand screen frame relay between
 * the browser's authorized getDisplayMedia MediaStream and the Python Voice Bridge.
 * Frames are held strictly in memory for a single request and never persisted or logged.
 */
@Service
public class VoiceBridgeScreenFrameService {

    public static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;
    private static final Set<String> ALLOWED_MIME_TYPES = Set.of("image/jpeg", "image/png");

    public record ScreenFrameResult(
            boolean ok,
            String status,
            String requestId,
            String correlationId,
            String workspaceSessionId,
            String mimeType,
            int width,
            int height,
            String frameBase64,
            String message
    ) {}

    private static final class PendingFrameRequest {
        final String requestId;
        final String correlationId;
        final Long userId;
        final String workspaceSessionId;
        final Instant createdAt;
        final Instant expiresAt;
        final CompletableFuture<ScreenFrameResult> future = new CompletableFuture<>();
        final AtomicBoolean consumed = new AtomicBoolean(false);

        PendingFrameRequest(String requestId, String correlationId, Long userId, String workspaceSessionId, Instant createdAt, Instant expiresAt) {
            this.requestId = requestId;
            this.correlationId = correlationId;
            this.userId = userId;
            this.workspaceSessionId = workspaceSessionId;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }
    }

    private final WorkspaceSessionService workspaceSessionService;
    private final ConcurrentHashMap<String, PendingFrameRequest> pendingByRequestId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> lastDeliveryStatusBySession = new ConcurrentHashMap<>();

    public VoiceBridgeScreenFrameService(WorkspaceSessionService workspaceSessionService) {
        this.workspaceSessionService = workspaceSessionService;
    }

    public ScreenFrameResult requestFrame(
            Long userId,
            String workspaceSessionId,
            String correlationId,
            int timeoutSeconds
    ) {
        if (userId == null || !workspaceSessionService.isSessionActiveForUser(userId, workspaceSessionId)) {
            return new ScreenFrameResult(
                    false, "workspace_session_required", "", safeStr(correlationId), safeStr(workspaceSessionId),
                    "", 0, 0, "", "Active workspace session is required for screen frame capture."
            );
        }
        String cleanSession = workspaceSessionId.trim();
        String reqId = "sf-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String corrId = (correlationId == null || correlationId.isBlank())
                ? UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : correlationId.trim();
        int boundedTimeout = Math.max(2, Math.min(timeoutSeconds, 15));
        Instant now = Instant.now();
        PendingFrameRequest pending = new PendingFrameRequest(
                reqId, corrId, userId, cleanSession, now, now.plusSeconds(boundedTimeout + 2L)
        );
        pendingByRequestId.put(reqId, pending);

        try {
            return pending.future.get(boundedTimeout, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            lastDeliveryStatusBySession.put(sessionKey(userId, cleanSession), "SCREEN_OBSERVATION_FAILED");
            return new ScreenFrameResult(
                    false, "screen_frame_timeout", reqId, corrId, cleanSession,
                    "", 0, 0, "", "Timed out waiting for browser screen-share frame."
            );
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new ScreenFrameResult(
                    false, "screen_frame_interrupted", reqId, corrId, cleanSession,
                    "", 0, 0, "", "Screen frame request was interrupted."
            );
        } catch (Exception ex) {
            return new ScreenFrameResult(
                    false, "screen_frame_failed", reqId, corrId, cleanSession,
                    "", 0, 0, "", "Screen frame acquisition failed."
            );
        } finally {
            pendingByRequestId.remove(reqId);
        }
    }

    public Map<String, Object> pollPendingRequest(Long userId, String workspaceSessionId) {
        if (userId == null || !workspaceSessionService.isSessionActiveForUser(userId, workspaceSessionId)) {
            return Map.of("ok", false, "status", "workspace_session_required", "pending", false);
        }
        String cleanSession = workspaceSessionId.trim();
        Instant now = Instant.now();
        pendingByRequestId.entrySet().removeIf(e -> !e.getValue().expiresAt.isAfter(now));

        PendingFrameRequest match = pendingByRequestId.values().stream()
                .filter(p -> p.userId.equals(userId)
                        && p.workspaceSessionId.equals(cleanSession)
                        && !p.consumed.get()
                        && p.expiresAt.isAfter(now))
                .findFirst()
                .orElse(null);

        String lastStatus = lastDeliveryStatusBySession.getOrDefault(sessionKey(userId, cleanSession), "");
        if (match == null) {
            return Map.of(
                    "ok", true,
                    "pending", false,
                    "workspace_session_id", cleanSession,
                    "last_delivery_status", lastStatus
            );
        }
        return Map.of(
                "ok", true,
                "pending", true,
                "request_id", match.requestId,
                "correlation_id", match.correlationId,
                "workspace_session_id", cleanSession,
                "last_delivery_status", lastStatus
        );
    }

    public Map<String, Object> submitFrame(
            Long userId,
            String workspaceSessionId,
            String requestId,
            String correlationId,
            boolean ok,
            String mimeType,
            Integer width,
            Integer height,
            String frameBase64,
            String errorStatus,
            String errorMessage
    ) {
        if (userId == null || !workspaceSessionService.isSessionActiveForUser(userId, workspaceSessionId)) {
            return Map.of("ok", false, "status", "workspace_session_required", "message", "Active workspace session is required.");
        }
        String cleanSession = workspaceSessionId.trim();
        if (requestId == null || requestId.isBlank()) {
            return Map.of("ok", false, "status", "invalid_request_id", "message", "requestId is required.");
        }
        PendingFrameRequest pending = pendingByRequestId.get(requestId.trim());
        if (pending == null || !pending.expiresAt.isAfter(Instant.now())) {
            return Map.of("ok", false, "status", "frame_request_not_found", "message", "Pending screen frame request expired or does not exist.");
        }
        if (!pending.userId.equals(userId) || !pending.workspaceSessionId.equals(cleanSession)) {
            return Map.of("ok", false, "status", "forbidden_frame_request", "message", "Frame request does not belong to this user or workspace session.");
        }
        if (correlationId != null && !correlationId.isBlank() && !pending.correlationId.equals(correlationId.trim())) {
            return Map.of("ok", false, "status", "correlation_mismatch", "message", "Frame correlationId mismatch.");
        }
        if (!pending.consumed.compareAndSet(false, true)) {
            return Map.of("ok", false, "status", "frame_replay_rejected", "message", "Frame request has already been fulfilled.");
        }

        if (!ok) {
            String errStat = (errorStatus == null || errorStatus.isBlank()) ? "screen_share_unavailable" : errorStatus.trim();
            String errMsg = (errorMessage == null || errorMessage.isBlank()) ? "Screen share frame unavailable." : errorMessage.trim();
            lastDeliveryStatusBySession.put(sessionKey(userId, cleanSession), "SCREEN_OBSERVATION_FAILED");
            pending.future.complete(new ScreenFrameResult(
                    false, errStat, pending.requestId, pending.correlationId, cleanSession,
                    "", 0, 0, "", errMsg
            ));
            return Map.of("ok", true, "status", "failure_recorded", "request_id", pending.requestId);
        }

        String normalizedMime = mimeType == null ? "" : mimeType.trim().toLowerCase();
        if (!ALLOWED_MIME_TYPES.contains(normalizedMime)) {
            return failPending(pending, userId, cleanSession, "unsupported_image_format", "Only image/jpeg and image/png frames are allowed.");
        }
        int w = width != null ? width : 0;
        int h = height != null ? height : 0;
        if (w <= 0 || h <= 0) {
            return failPending(pending, userId, cleanSession, "invalid_frame_dimensions", "Frame dimensions must be positive.");
        }
        if (frameBase64 == null || frameBase64.isBlank()) {
            return failPending(pending, userId, cleanSession, "empty_frame", "Frame payload is empty.");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(frameBase64.trim());
        } catch (IllegalArgumentException ex) {
            return failPending(pending, userId, cleanSession, "invalid_frame_encoding", "Frame payload is not valid base64.");
        }
        if (decoded.length == 0) {
            return failPending(pending, userId, cleanSession, "empty_frame", "Decoded frame is empty.");
        }
        if (decoded.length > MAX_FRAME_BYTES) {
            return failPending(pending, userId, cleanSession, "frame_too_large", "Encoded frame exceeds 4 MB limit.");
        }

        pending.future.complete(new ScreenFrameResult(
                true, "frame_received", pending.requestId, pending.correlationId, cleanSession,
                normalizedMime, w, h, frameBase64.trim(), "Screen frame received."
        ));
        return Map.of(
                "ok", true,
                "status", "frame_accepted",
                "request_id", pending.requestId,
                "correlation_id", pending.correlationId
        );
    }

    public Map<String, Object> ackDelivery(
            Long userId,
            String workspaceSessionId,
            String requestId,
            String correlationId,
            boolean delivered
    ) {
        if (userId == null || !workspaceSessionService.isSessionActiveForUser(userId, workspaceSessionId)) {
            return Map.of("ok", false, "status", "workspace_session_required");
        }
        String status = delivered ? "FRAME_DELIVERED" : "SCREEN_OBSERVATION_FAILED";
        lastDeliveryStatusBySession.put(sessionKey(userId, workspaceSessionId.trim()), status);
        return Map.of(
                "ok", true,
                "delivery_status", status,
                "request_id", safeStr(requestId),
                "correlation_id", safeStr(correlationId)
        );
    }

    private Map<String, Object> failPending(
            PendingFrameRequest pending,
            Long userId,
            String cleanSession,
            String status,
            String message
    ) {
        lastDeliveryStatusBySession.put(sessionKey(userId, cleanSession), "SCREEN_OBSERVATION_FAILED");
        pending.future.complete(new ScreenFrameResult(
                false, status, pending.requestId, pending.correlationId, cleanSession,
                "", 0, 0, "", message
        ));
        return Map.of("ok", false, "status", status, "message", message);
    }

    private static String sessionKey(Long userId, String sessionId) {
        return userId + ":" + sessionId;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}
