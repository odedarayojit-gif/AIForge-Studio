package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-authoritative workspace session and task authorization registry.
 * Ensures an Autonomous Worker running in a workspace session can claim ONLY
 * tasks explicitly authorized for that user and active session.
 */
@Service
public class WorkspaceSessionService {

    public static final long DEFAULT_SESSION_TTL_SECONDS = 14400L;

    public static final class WorkspaceSession {
        private final String sessionId;
        private final Long userId;
        private final Instant createdAt;
        private volatile Instant expiresAt;
        private volatile boolean active;
        private final Set<String> authorizedTaskIds = ConcurrentHashMap.newKeySet();

        public WorkspaceSession(String sessionId, Long userId, Instant createdAt, Instant expiresAt) {
            this.sessionId = sessionId;
            this.userId = userId;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
            this.active = true;
        }

        public String getSessionId() { return sessionId; }
        public Long getUserId() { return userId; }
        public Instant getCreatedAt() { return createdAt; }
        public Instant getExpiresAt() { return expiresAt; }
        public boolean isActive() { return active; }
        public Set<String> getAuthorizedTaskIds() { return authorizedTaskIds; }
    }

    private final ConcurrentHashMap<String, WorkspaceSession> sessions = new ConcurrentHashMap<>();

    public WorkspaceSession createOrGetActiveSession(Long userId, String requestedSessionId) {
        if (userId == null) {
            throw new IllegalArgumentException("userId is required");
        }
        Instant now = Instant.now();
        if (requestedSessionId != null && !requestedSessionId.isBlank()) {
            WorkspaceSession existing = sessions.get(requestedSessionId.trim());
            if (existing != null && existing.getUserId().equals(userId)
                    && existing.isActive() && existing.getExpiresAt().isAfter(now)) {
                existing.expiresAt = now.plusSeconds(DEFAULT_SESSION_TTL_SECONDS);
                return existing;
            }
        }
        String sid = "ws-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        WorkspaceSession created = new WorkspaceSession(sid, userId, now, now.plusSeconds(DEFAULT_SESSION_TTL_SECONDS));
        sessions.put(sid, created);
        return created;
    }

    public boolean authorizeTask(Long userId, String sessionId, String taskId) {
        if (userId == null || sessionId == null || sessionId.isBlank() || taskId == null || taskId.isBlank()) {
            return false;
        }
        WorkspaceSession session = sessions.get(sessionId.trim());
        Instant now = Instant.now();
        if (session == null || !session.getUserId().equals(userId)
                || !session.isActive() || !session.getExpiresAt().isAfter(now)) {
            return false;
        }
        session.getAuthorizedTaskIds().add(taskId.trim());
        return true;
    }

    public boolean revokeTask(Long userId, String sessionId, String taskId) {
        if (userId == null || sessionId == null || sessionId.isBlank() || taskId == null || taskId.isBlank()) {
            return false;
        }
        WorkspaceSession session = sessions.get(sessionId.trim());
        if (session == null || !session.getUserId().equals(userId)) {
            return false;
        }
        return session.getAuthorizedTaskIds().remove(taskId.trim());
    }

    public boolean isSessionActiveForUser(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        WorkspaceSession session = sessions.get(sessionId.trim());
        Instant now = Instant.now();
        return session != null && session.getUserId().equals(userId)
                && session.isActive() && session.getExpiresAt().isAfter(now);
    }

    public java.util.Optional<WorkspaceSession> getActiveSessionForUser(Long userId) {
        if (userId == null) {
            return java.util.Optional.empty();
        }
        Instant now = Instant.now();
        return sessions.values().stream()
                .filter(s -> s.getUserId().equals(userId) && s.isActive() && s.getExpiresAt().isAfter(now))
                .max(java.util.Comparator.comparing(WorkspaceSession::getCreatedAt));
    }

    public boolean isTaskAuthorizedForSession(Long userId, String sessionId, String taskId) {
        if (userId == null || sessionId == null || sessionId.isBlank() || taskId == null || taskId.isBlank()) {
            return false;
        }
        WorkspaceSession session = sessions.get(sessionId.trim());
        Instant now = Instant.now();
        if (session == null || !session.getUserId().equals(userId)
                || !session.isActive() || !session.getExpiresAt().isAfter(now)) {
            return false;
        }
        return session.getAuthorizedTaskIds().contains(taskId.trim());
    }

    public void deactivateSession(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        WorkspaceSession session = sessions.get(sessionId.trim());
        if (session != null && session.getUserId().equals(userId)) {
            session.active = false;
            session.getAuthorizedTaskIds().clear();
        }
    }

    public Map<String, Object> getSessionStatus(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return Map.of("active", false, "authorized_task_count", 0);
        }
        WorkspaceSession session = sessions.get(sessionId.trim());
        Instant now = Instant.now();
        boolean active = session != null && session.getUserId().equals(userId)
                && session.isActive() && session.getExpiresAt().isAfter(now);
        if (!active) {
            return Map.of("active", false, "session_id", sessionId.trim(), "authorized_task_count", 0);
        }
        return Map.of(
                "active", true,
                "session_id", session.getSessionId(),
                "authorized_task_count", session.getAuthorizedTaskIds().size(),
                "authorized_task_ids", session.getAuthorizedTaskIds().stream().sorted().toList(),
                "expires_at", session.getExpiresAt().toString()
        );
    }
}
