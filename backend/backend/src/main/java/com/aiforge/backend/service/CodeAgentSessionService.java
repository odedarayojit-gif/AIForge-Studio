package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class CodeAgentSessionService {

    private static final long IDLE_TIMEOUT_MS =
            2 * 60 * 1000L;

    private final Map<Long, Session> sessions =
            new ConcurrentHashMap<>();

    // =========================================
    // START / RESTART AGENT SESSION
    // =========================================

    public void start(Long projectId) {

        if (projectId == null) {
            return;
        }

        Session session =
                new Session();

        session.lastActivityTime =
                System.currentTimeMillis();

        session.cancelled = false;

        sessions.put(
                projectId,
                session
        );
    }

    // =========================================
    // USER ACTIVITY / HEARTBEAT
    // =========================================

    public void activity(Long projectId) {

        if (projectId == null) {
            return;
        }

        Session session =
                sessions.get(projectId);

        if (session == null) {
            return;
        }

        if (session.cancelled) {
            return;
        }

        session.lastActivityTime =
                System.currentTimeMillis();
    }

    // =========================================
    // EXPLICIT CANCEL
    // NEW CHAT / CHAT SWITCH / STOP
    // =========================================

    public void cancel(Long projectId) {

        if (projectId == null) {
            return;
        }

        Session session =
                sessions.get(projectId);

        if (session == null) {
            return;
        }

        session.cancelled = true;
    }

    // =========================================
    // CHECK WHETHER AGENT IS STILL ACTIVE
    // =========================================

    public boolean isActive(Long projectId) {

        if (projectId == null) {
            return false;
        }

        Session session =
                sessions.get(projectId);

        if (session == null) {
            return false;
        }

        if (session.cancelled) {
            return false;
        }

        long now =
                System.currentTimeMillis();

        long idleTime =
                now - session.lastActivityTime;

        if (idleTime >= IDLE_TIMEOUT_MS) {

            session.cancelled = true;

            return false;
        }

        return true;
    }

    // =========================================
    // THROW WHEN AGENT MUST STOP
    // =========================================

    public void checkActive(Long projectId) {

        if (!isActive(projectId)) {

            throw new CodeAgentCancelledException(
                    "Code Agent stopped because there was no activity for 2 minutes."
            );
        }
    }

    // =========================================
    // REMOVE SESSION
    // =========================================

    public void remove(Long projectId) {

        if (projectId == null) {
            return;
        }

        sessions.remove(projectId);
    }

    // =========================================
    // SESSION
    // =========================================

    private static class Session {

        private volatile long lastActivityTime;

        private volatile boolean cancelled;
    }

    // =========================================
    // CUSTOM EXCEPTION
    // =========================================

    public static class CodeAgentCancelledException
            extends RuntimeException {

        public CodeAgentCancelledException(
                String message
        ) {

            super(message);
        }
    }
}