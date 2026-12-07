package com.aiforge.backend.mission;

import java.util.Set;

/**
 * Durable mission lifecycle states stored in {@code agent_tasks.status} (max 32 chars).
 */
public enum MissionState {
    MISSION_CREATED,
    INTENT_VALIDATED,
    PLAN_PREPARED,
    DISCOVERING,
    SEARCHING,
    EVALUATING,
    EXECUTING_PERMITTED_ACTIONS,
    WAITING_USER,
    WAITING_APPROVAL,
    WAITING_AUTHENTICATION,
    WAITING_CAPTCHA,
    WAITING_MISSING_INFORMATION,
    WAITING_EXTERNAL_RESOURCE,
    RESUMING,
    VERIFYING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED;

    public static final Set<String> TERMINAL_STATES = Set.of(
            COMPLETED.name(),
            FAILED.name(),
            CANCELLED.name()
    );

    public static final Set<String> WAITING_STATES = Set.of(
            WAITING_USER.name(),
            WAITING_APPROVAL.name(),
            WAITING_AUTHENTICATION.name(),
            WAITING_CAPTCHA.name(),
            WAITING_MISSING_INFORMATION.name(),
            WAITING_EXTERNAL_RESOURCE.name(),
            PAUSED.name()
    );

    public static boolean isTerminal(String status) {
        return status != null && TERMINAL_STATES.contains(status.trim().toUpperCase());
    }

    public static boolean isWaiting(String status) {
        return status != null && WAITING_STATES.contains(status.trim().toUpperCase());
    }
}
