package com.aiforge.backend.service;

import com.aiforge.backend.entity.AutonomyMode;
import com.aiforge.backend.entity.EngineeringTaskPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Set;

/**
 * Centralized server-side action classification and authorization layer.
 * Classification is based strictly on canonical tool/action identifiers,
 * target resource, task scope, and immutable policy — never on AI self-declared risk.
 * Unknown actions fail closed to APPROVAL_REQUIRED.
 */
@Service
public class AutonomyClassificationService {

    public enum ActionTier {
        AUTO_EXECUTE,
        APPROVAL_REQUIRED,
        EXPLICIT_PERMISSION_REQUIRED
    }

    private static final Set<String> EXPLICIT_PERMISSION_ACTIONS = Set.of(
            "purchase", "payment", "checkout", "live_order", "trade_order",
            "send_message", "send_email", "client_message", "publish",
            "social_publish", "delete_user_data", "deploy_production",
            "credential_change", "security_setting_change", "irreversible_external"
    );

    private static final Set<String> APPROVAL_REQUIRED_ACTIONS = Set.of(
            "apply_guarded_batch", "batch_edit", "guarded_batch_edit",
            "write_file", "create_file", "modify_file", "delete_file",
            "install_package", "dependency_change", "state_modifying_command",
            "db_modify", "external_submit", "browser_side_effect",
            "config_change", "deploy"
    );

    private static final Set<String> AUTO_EXECUTE_ACTIONS = Set.of(
            "screen_read", "read_page_content", "list_tabs", "open_tab", "focus_tab",
            "read_file", "unified_context", "collect_context", "analyze_logs",
            "dependency_analysis", "run_evidence_diagnosis_stage", "diagnosis",
            "prepare_plan", "prepare_proposal", "static_analysis", "health_check",
            "allowlisted_validation", "post_action_verify", "report_result"
    );

    private final AutonomyMode defaultMode;

    public AutonomyClassificationService(
            @Value("${aiforge.autonomy.default-mode:BALANCED_AUTONOMY}") String configuredDefaultMode
    ) {
        this.defaultMode = parseModeOrDefault(configuredDefaultMode);
    }

    public AutonomyMode getDefaultMode() {
        return defaultMode;
    }

    public static AutonomyMode parseModeOrDefault(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return AutonomyMode.BALANCED_AUTONOMY;
        }
        try {
            return AutonomyMode.valueOf(rawMode.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return AutonomyMode.BALANCED_AUTONOMY;
        }
    }

    public ActionTier classifyAction(
            AutonomyMode mode,
            String canonicalTool,
            String canonicalAction,
            EngineeringTaskPolicy policy
    ) {
        AutonomyMode effectiveMode = mode != null ? mode : defaultMode;
        String tool = canonicalTool == null ? "" : canonicalTool.trim().toLowerCase(Locale.ROOT);
        String action = canonicalAction == null ? "" : canonicalAction.trim().toLowerCase(Locale.ROOT);

        if (EXPLICIT_PERMISSION_ACTIONS.contains(tool) || EXPLICIT_PERMISSION_ACTIONS.contains(action)) {
            return ActionTier.EXPLICIT_PERMISSION_REQUIRED;
        }
        if (APPROVAL_REQUIRED_ACTIONS.contains(tool) || APPROVAL_REQUIRED_ACTIONS.contains(action)) {
            return ActionTier.APPROVAL_REQUIRED;
        }
        if (effectiveMode == AutonomyMode.STRICT_APPROVAL) {
            return ActionTier.APPROVAL_REQUIRED;
        }
        if (AUTO_EXECUTE_ACTIONS.contains(tool) || AUTO_EXECUTE_ACTIONS.contains(action)) {
            return ActionTier.AUTO_EXECUTE;
        }
        // Fail closed for any unknown action
        return ActionTier.APPROVAL_REQUIRED;
    }
}
