package com.aiforge.backend.service;

import com.aiforge.backend.entity.*;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ApprovalRequestRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

@Service
public class ApprovalGateService {

    private static final Set<String> TERMINAL_TASK_STATUSES = Set.of("completed", "failed", "cancelled");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private static final long HIGH_RISK_TTL_SECONDS = 900L;
    private static final long CRITICAL_RISK_TTL_SECONDS = 300L;

    private final ApprovalRequestRepository approvalRepository;
    private final AgentTaskRepository taskRepository;
    private final AgentTaskActionRepository actionRepository;

    @Autowired
    public ApprovalGateService(
            ApprovalRequestRepository approvalRepository,
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository
    ) {
        this.approvalRepository = approvalRepository;
        this.taskRepository = taskRepository;
        this.actionRepository = actionRepository;
    }

    public static String computeCanonicalPayloadHash(Map<String, Object> payload) {
        try {
            Map<String, Object> safe = payload == null ? Map.of() : payload;
            String canonicalJson = CANONICAL_MAPPER.writeValueAsString(safe);
            return sha256Hex(canonicalJson);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to canonicalize approval payload", e);
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String generateNonceHash() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return sha256Hex(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    }

    public static ApprovalRiskLevel resolveRiskLevel(String requestedRisk, String actionType) {
        if (requestedRisk != null && !requestedRisk.isBlank()) {
            try {
                return ApprovalRiskLevel.valueOf(requestedRisk.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // Fall back to actionType policy
            }
        }
        String norm = actionType == null ? "" : actionType.trim().toLowerCase(Locale.ROOT);
        if (norm.contains("payment") || norm.contains("contract") || norm.contains("live_order") || norm.contains("trade_order")) {
            return ApprovalRiskLevel.CRITICAL;
        }
        if (norm.contains("send_message") || norm.contains("client_message") || norm.contains("proposal")
                || norm.contains("social_publish") || norm.contains("publish")) {
            return ApprovalRiskLevel.HIGH;
        }
        if (norm.contains("write") || norm.contains("render") || norm.contains("draft")) {
            return ApprovalRiskLevel.MEDIUM;
        }
        return ApprovalRiskLevel.HIGH;
    }

    public static String resolvePolicyName(ApprovalRiskLevel risk) {
        return switch (risk) {
            case LOW -> "POLICY_LOW_AUTONOMOUS";
            case MEDIUM -> "POLICY_MEDIUM_WORKSPACE_GUARDED";
            case HIGH -> "POLICY_HIGH_EXPLICIT_APPROVAL";
            case CRITICAL -> "POLICY_CRITICAL_TWO_STEP_SHORT_TTL";
        };
    }

    /**
     * Phase A — Prepare an immutable, payload-bound approval intent and pause the task in WAITING_USER.
     */
    @Transactional
    public Map<String, Object> prepareApproval(
            User user,
            String taskId,
            String actionType,
            String resourceOrDestination,
            String actionPreview,
            Map<String, Object> payload,
            String idempotencyKey,
            String requestedRiskLevel,
            Long ttlSeconds
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        String cleanAction = safeTrim(actionType, 100);
        String cleanDest = safeTrim(resourceOrDestination, 500);
        String cleanPreview = safeTrim(actionPreview, 4000);
        String cleanKey = safeTrim(idempotencyKey, 128);
        if (cleanAction.isEmpty() || cleanDest.isEmpty() || cleanPreview.isEmpty() || cleanKey.isEmpty()) {
            return response(false, "invalid_approval_request", "actionType, resourceOrDestination, actionPreview, and idempotencyKey are required.");
        }

        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(taskId, user.getId()).orElse(null);
        if (task == null) {
            return response(false, "task_not_found", "Task not found or not owned by authenticated user.");
        }
        if (TERMINAL_TASK_STATUSES.contains(task.getStatus())) {
            return response(false, "task_terminal", "Cannot create approval for a terminal task.");
        }

        String payloadHash = computeCanonicalPayloadHash(payload);
        ApprovalRiskLevel riskLevel = resolveRiskLevel(requestedRiskLevel, cleanAction);
        String policyName = resolvePolicyName(riskLevel);

        Optional<ApprovalRequest> existingOpt = approvalRepository.findByTask_TaskIdAndIdempotencyKey(taskId, cleanKey);
        if (existingOpt.isPresent()) {
            ApprovalRequest existing = existingOpt.get();
            if (!Objects.equals(existing.getPayloadHash(), payloadHash)
                    || !Objects.equals(existing.getActionType(), cleanAction)
                    || !Objects.equals(existing.getResourceOrDestination(), cleanDest)) {
                return response(false, "payload_mismatch", "Idempotency key already bound to a different payload or destination.");
            }
            Map<String, Object> out = response(true, "approval_already_prepared", null);
            out.put("idempotent_replay", true);
            out.put("approval", toApprovalMap(existing));
            return out;
        }

        Instant now = Instant.now();
        long defaultTtl = riskLevel == ApprovalRiskLevel.CRITICAL ? CRITICAL_RISK_TTL_SECONDS : HIGH_RISK_TTL_SECONDS;
        long effectiveTtl = ttlSeconds != null && ttlSeconds > 0
                ? Math.min(ttlSeconds, riskLevel == ApprovalRiskLevel.CRITICAL ? CRITICAL_RISK_TTL_SECONDS : 3600L)
                : defaultTtl;

        ApprovalRequest ar = new ApprovalRequest();
        ar.setApprovalId(UUID.randomUUID().toString());
        ar.setTask(task);
        ar.setUser(user);
        ar.setActionType(cleanAction);
        ar.setResourceOrDestination(cleanDest);
        ar.setActionPreview(cleanPreview);
        ar.setPayloadHash(payloadHash);
        ar.setIdempotencyKey(cleanKey);
        ar.setRiskLevel(riskLevel);
        ar.setPolicyName(policyName);
        ar.setNonceHash(generateNonceHash());
        if (riskLevel == ApprovalRiskLevel.CRITICAL) {
            ar.setSecondNonceHash(generateNonceHash());
            ar.setRequiredConfirmations(2);
        } else {
            ar.setRequiredConfirmations(riskLevel == ApprovalRiskLevel.LOW ? 0 : 1);
        }
        ar.setConfirmationStep(0);
        ar.setStatus(riskLevel == ApprovalRiskLevel.LOW ? ApprovalState.APPROVED : ApprovalState.PENDING);
        ar.setExpiresAt(now.plusSeconds(effectiveTtl));
        ar.setCreatedAt(now);
        ar.setUpdatedAt(now);
        ar.setAuditHistoryJson(appendAuditEntry("[]", "PREPARED", user.getId(), "Prepared " + riskLevel + " approval intent"));

        approvalRepository.save(ar);

        if (ar.getStatus() == ApprovalState.PENDING) {
            task.setStatus("waiting_user");
            task.setCurrentStepDescription("Approval required (" + riskLevel + "): " + cleanAction + " -> " + cleanDest);
            task.setUpdatedAt(now);
            taskRepository.save(task);
        }

        Map<String, Object> out = response(true, ar.getStatus() == ApprovalState.PENDING ? "approval_required" : "approval_auto_low", null);
        out.put("approval", toApprovalMap(ar));
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listApprovals(User user, String taskId) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        if (taskRepository.findByTaskIdAndUser_Id(taskId, user.getId()).isEmpty()) {
            return response(false, "task_not_found", "Task not found or not owned by authenticated user.");
        }
        List<Map<String, Object>> items = approvalRepository
                .findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(taskId, user.getId())
                .stream()
                .map(this::toApprovalMap)
                .toList();
        Map<String, Object> out = response(true, "ok", null);
        out.put("approvals", items);
        return out;
    }

    /**
     * Phase B — Authorize (approve) a pending approval request by the authenticated task owner.
     * Never directly executes external side effects.
     */
    @Transactional
    public Map<String, Object> approve(User user, String taskId, String approvalId, String expectedPayloadHash, String note) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(taskId, user.getId()).orElse(null);
        if (task == null) {
            return response(false, "task_not_found", "Task not found or not owned by authenticated user.");
        }
        if (TERMINAL_TASK_STATUSES.contains(task.getStatus())) {
            return response(false, "task_terminal", "Cannot approve actions on a terminal task.");
        }

        ApprovalRequest ar = approvalRepository.findOwnedForUpdate(approvalId, taskId, user.getId()).orElse(null);
        if (ar == null) {
            return response(false, "approval_not_found", "Approval request not found or not owned by user.");
        }

        Instant now = Instant.now();
        if (expectedPayloadHash != null && !expectedPayloadHash.isBlank()
                && !Objects.equals(ar.getPayloadHash(), expectedPayloadHash.trim())) {
            return response(false, "payload_mismatch", "Payload hash mismatch; approval invalidated.");
        }

        if (ar.getStatus() == ApprovalState.APPROVED) {
            Map<String, Object> out = response(true, "already_approved", null);
            out.put("idempotent_replay", true);
            out.put("approval", toApprovalMap(ar));
            return out;
        }
        if (ar.getStatus() != ApprovalState.PENDING) {
            return response(false, "invalid_approval_state", "Approval is in state " + ar.getStatus() + " and cannot be approved.");
        }
        if (now.isAfter(ar.getExpiresAt())) {
            ar.setStatus(ApprovalState.EXPIRED);
            ar.setUpdatedAt(now);
            ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), "EXPIRED", user.getId(), "Approval expired before confirmation"));
            approvalRepository.save(ar);
            return response(false, "approval_expired", "Approval request has expired.");
        }

        int nextStep = ar.getConfirmationStep() + 1;
        ar.setConfirmationStep(nextStep);
        ar.setUpdatedAt(now);

        String cleanNote = safeTrim(note, 500);
        if (nextStep < ar.getRequiredConfirmations()) {
            ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), "CONFIRMATION_STEP_" + nextStep, user.getId(), cleanNote));
            approvalRepository.save(ar);
            Map<String, Object> out = response(true, "confirmation_step_recorded", "First confirmation recorded; second confirmation required for CRITICAL action.");
            out.put("approval", toApprovalMap(ar));
            return out;
        }

        ar.setStatus(ApprovalState.APPROVED);
        ar.setDecidedAt(now);
        ar.setDecidedByUserId(user.getId());
        if (!cleanNote.isEmpty()) {
            ar.setDecisionNote(cleanNote);
        }
        ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), "APPROVED", user.getId(), cleanNote));
        approvalRepository.save(ar);

        // Resume task through existing guarded lifecycle if no other pending approvals remain
        List<ApprovalRequest> remainingPending = approvalRepository.findByTask_TaskIdAndStatusOrderByCreatedAtAsc(taskId, ApprovalState.PENDING);
        if ("waiting_user".equals(task.getStatus()) && remainingPending.isEmpty()) {
            task.setStatus("queued");
            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
            task.setCurrentStepDescription("Approved by user; queued for guarded execution");
            task.setUpdatedAt(now);
            taskRepository.save(task);
        }

        Map<String, Object> out = response(true, "approved", null);
        out.put("approval", toApprovalMap(ar));
        out.put("task_status", task.getStatus());
        return out;
    }

    /**
     * Phase B — Reject a pending approval request by the authenticated task owner.
     */
    @Transactional
    public Map<String, Object> reject(User user, String taskId, String approvalId, String note) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(taskId, user.getId()).orElse(null);
        if (task == null) {
            return response(false, "task_not_found", "Task not found or not owned by authenticated user.");
        }
        if (TERMINAL_TASK_STATUSES.contains(task.getStatus())) {
            return response(false, "task_terminal", "Cannot reject actions on a terminal task.");
        }

        ApprovalRequest ar = approvalRepository.findOwnedForUpdate(approvalId, taskId, user.getId()).orElse(null);
        if (ar == null) {
            return response(false, "approval_not_found", "Approval request not found or not owned by user.");
        }
        if (ar.getStatus() == ApprovalState.REJECTED) {
            Map<String, Object> out = response(true, "already_rejected", null);
            out.put("idempotent_replay", true);
            out.put("approval", toApprovalMap(ar));
            return out;
        }
        if (ar.getStatus() != ApprovalState.PENDING && ar.getStatus() != ApprovalState.APPROVED) {
            return response(false, "invalid_approval_state", "Approval is in state " + ar.getStatus() + " and cannot be rejected.");
        }

        Instant now = Instant.now();
        String cleanNote = safeTrim(note, 500);
        ar.setStatus(ApprovalState.REJECTED);
        ar.setDecidedAt(now);
        ar.setDecidedByUserId(user.getId());
        if (!cleanNote.isEmpty()) {
            ar.setDecisionNote(cleanNote);
        }
        ar.setUpdatedAt(now);
        ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), "REJECTED", user.getId(), cleanNote));
        approvalRepository.save(ar);

        task.setStatus("cancelled");
        task.setFinishedAt(now);
        task.setUpdatedAt(now);
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);
        task.setCurrentStepDescription("Action rejected by user: " + ar.getActionType());
        taskRepository.save(task);

        Map<String, Object> out = response(true, "rejected", null);
        out.put("approval", toApprovalMap(ar));
        out.put("task_status", task.getStatus());
        return out;
    }

    /**
     * Execution Boundary — Atomically revalidate approval, payload hash, and worker lease before external side effects.
     */
    @Transactional
    public Map<String, Object> beginApprovedExecution(
            User user,
            String taskId,
            String approvalId,
            String workerId,
            String expectedPayloadHash
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        String cleanWorker = safeTrim(workerId, 100);
        if (cleanWorker.isEmpty()) {
            return response(false, "invalid_worker_id", "Worker ID is required.");
        }

        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(taskId, user.getId()).orElse(null);
        if (task == null) {
            return response(false, "task_not_found", "Task not found or not owned by authenticated user.");
        }
        Instant now = Instant.now();
        if (!"running".equals(task.getStatus())
                || !cleanWorker.equals(task.getWorkerId())
                || task.getLeaseExpiresAt() == null
                || !task.getLeaseExpiresAt().isAfter(now)) {
            return response(false, "lease_not_owned", "Worker does not hold an active lease on this task.");
        }

        ApprovalRequest ar = approvalRepository.findOwnedForUpdate(approvalId, taskId, user.getId()).orElse(null);
        if (ar == null) {
            return response(false, "missing_approval", "No matching approval request found.");
        }
        if (ar.getStatus() == ApprovalState.REJECTED) {
            return response(false, "approval_rejected", "Action was rejected by the user.");
        }
        if (ar.getStatus() == ApprovalState.EXPIRED || (ar.getStatus() == ApprovalState.PENDING && now.isAfter(ar.getExpiresAt()))
                || (ar.getStatus() == ApprovalState.APPROVED && now.isAfter(ar.getExpiresAt()))) {
            ar.setStatus(ApprovalState.EXPIRED);
            ar.setUpdatedAt(now);
            ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), "EXPIRED", user.getId(), "Expired before execution"));
            approvalRepository.save(ar);
            return response(false, "approval_expired", "Approval has expired.");
        }
        if (ar.getStatus() == ApprovalState.PENDING) {
            return response(false, "missing_approval", "Approval is still pending user confirmation.");
        }
        if (ar.getStatus() == ApprovalState.EXECUTED) {
            return response(false, "already_executed", "Approved action was already executed.");
        }
        if (ar.getStatus() == ApprovalState.OUTCOME_UNKNOWN) {
            return response(false, "outcome_unknown", "Previous execution outcome is unknown; manual inspection required before any retry.");
        }
        if (ar.getStatus() == ApprovalState.EXECUTING) {
            return response(false, "execution_in_progress", "Another worker is already executing this approved action.");
        }
        if (ar.getStatus() != ApprovalState.APPROVED) {
            return response(false, "invalid_approval_state", "Approval is not in APPROVED state: " + ar.getStatus());
        }
        if (expectedPayloadHash == null || !Objects.equals(ar.getPayloadHash(), expectedPayloadHash.trim())) {
            return response(false, "payload_mismatch", "Execution payload hash does not match approved payload.");
        }

        ar.setStatus(ApprovalState.EXECUTING);
        ar.setExecutionState("started");
        ar.setExecutingWorkerId(cleanWorker);
        ar.setUpdatedAt(now);
        ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), "EXECUTING", user.getId(), "Worker " + cleanWorker + " began execution"));
        approvalRepository.save(ar);

        // Pre-flight AgentTaskAction intent
        String actionKey = "approval:" + ar.getApprovalId();
        if (actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, actionKey).isEmpty()) {
            AgentTaskAction preflight = new AgentTaskAction();
            preflight.setTask(task);
            preflight.setAttempt(1);
            preflight.setStep(task.getCurrentStep());
            preflight.setCompleted(false);
            preflight.setTool("approval_gate");
            preflight.setAction(ar.getActionType());
            preflight.setSuccessful(false);
            preflight.setResultStatus("started");
            preflight.setIdempotencyKey(actionKey);
            preflight.setExecutionState("started");
            preflight.setTarget(safeTrim(ar.getResourceOrDestination(), 255));
            preflight.setCreatedAt(now);
            actionRepository.save(preflight);
        }

        Map<String, Object> out = response(true, "execution_authorized", null);
        out.put("approval", toApprovalMap(ar));
        return out;
    }

    /**
     * Execution Boundary — Record final outcome (EXECUTED, FAILED, or OUTCOME_UNKNOWN).
     */
    @Transactional
    public Map<String, Object> completeApprovedExecution(
            User user,
            String taskId,
            String approvalId,
            String workerId,
            String outcome,
            String detail
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        String cleanWorker = safeTrim(workerId, 100);
        String normOutcome = outcome == null ? "" : outcome.trim().toUpperCase(Locale.ROOT);
        ApprovalState targetState;
        String actionExecState;
        boolean actionSuccess;
        switch (normOutcome) {
            case "EXECUTED", "SUCCEEDED" -> {
                targetState = ApprovalState.EXECUTED;
                actionExecState = "succeeded";
                actionSuccess = true;
            }
            case "FAILED" -> {
                targetState = ApprovalState.FAILED;
                actionExecState = "failed";
                actionSuccess = false;
            }
            case "OUTCOME_UNKNOWN" -> {
                targetState = ApprovalState.OUTCOME_UNKNOWN;
                actionExecState = "outcome_unknown";
                actionSuccess = false;
            }
            default -> {
                return response(false, "invalid_outcome", "Outcome must be EXECUTED, FAILED, or OUTCOME_UNKNOWN.");
            }
        }

        ApprovalRequest ar = approvalRepository.findOwnedForUpdate(approvalId, taskId, user.getId()).orElse(null);
        if (ar == null) {
            return response(false, "approval_not_found", "Approval request not found.");
        }
        if (ar.getStatus() != ApprovalState.EXECUTING) {
            return response(false, "invalid_approval_state", "Approval must be in EXECUTING state.");
        }
        if (!Objects.equals(cleanWorker, ar.getExecutingWorkerId())) {
            return response(false, "worker_mismatch", "Only the executing worker may finalize this approval.");
        }

        Instant now = Instant.now();
        ar.setStatus(targetState);
        ar.setExecutionState(actionExecState);
        ar.setUpdatedAt(now);
        ar.setAuditHistoryJson(appendAuditEntry(ar.getAuditHistoryJson(), targetState.name(), user.getId(), safeTrim(detail, 300)));
        approvalRepository.save(ar);

        actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, "approval:" + ar.getApprovalId())
                .ifPresent(action -> {
                    action.setExecutionState(actionExecState);
                    action.setCompleted(targetState != ApprovalState.OUTCOME_UNKNOWN);
                    action.setSuccessful(actionSuccess);
                    action.setResultStatus(safeTrim(normOutcome.toLowerCase(Locale.ROOT), 100));
                    actionRepository.save(action);
                });

        Map<String, Object> out = response(true, targetState.name().toLowerCase(Locale.ROOT), null);
        out.put("approval", toApprovalMap(ar));
        return out;
    }

    public Map<String, Object> toApprovalMap(ApprovalRequest ar) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("approval_id", ar.getApprovalId());
        map.put("task_id", ar.getTask().getTaskId());
        map.put("action_type", ar.getActionType());
        map.put("resource_or_destination", ar.getResourceOrDestination());
        map.put("action_preview", ar.getActionPreview());
        map.put("payload_hash", ar.getPayloadHash());
        map.put("idempotency_key", ar.getIdempotencyKey());
        map.put("risk_level", ar.getRiskLevel().name());
        map.put("policy_name", ar.getPolicyName());
        map.put("status", ar.getStatus().name());
        map.put("confirmation_step", ar.getConfirmationStep());
        map.put("required_confirmations", ar.getRequiredConfirmations());
        map.put("expires_at", ar.getExpiresAt().toString());
        map.put("created_at", ar.getCreatedAt().toString());
        map.put("updated_at", ar.getUpdatedAt().toString());
        map.put("decided_at", ar.getDecidedAt() != null ? ar.getDecidedAt().toString() : null);
        map.put("decision_note", ar.getDecisionNote());
        map.put("execution_state", ar.getExecutionState());
        map.put("audit_history_json", ar.getAuditHistoryJson());
        return map;
    }

    private String appendAuditEntry(String existingJson, String event, Long actorUserId, String detail) {
        try {
            List<Map<String, Object>> list = existingJson == null || existingJson.isBlank()
                    ? new ArrayList<>()
                    : CANONICAL_MAPPER.readValue(existingJson, CANONICAL_MAPPER.getTypeFactory().constructCollectionType(List.class, Map.class));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("event", event);
            entry.put("actor_user_id", actorUserId);
            if (detail != null && !detail.isBlank()) {
                entry.put("detail", detail);
            }
            list.add(entry);
            return CANONICAL_MAPPER.writeValueAsString(list);
        } catch (Exception e) {
            return existingJson != null ? existingJson : "[]";
        }
    }

    private static String safeTrim(String value, int maxLen) {
        if (value == null) return "";
        String t = value.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private static Map<String, Object> response(boolean ok, String status, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ok", ok);
        map.put("status", status);
        if (message != null && !message.isBlank()) {
            map.put("message", message);
        }
        return map;
    }
}
