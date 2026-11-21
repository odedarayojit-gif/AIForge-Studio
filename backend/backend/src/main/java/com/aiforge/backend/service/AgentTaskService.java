
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectRepository;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

@Service
public class AgentTaskService {

    private static final Set<String> ACTIVE_STATUSES = Set.of(
            "queued",
            "running",
            "paused",
            "waiting_user"
    );

    private static final Set<String> TERMINAL_STATUSES = Set.of(
            "completed",
            "failed",
            "cancelled"
    );

    private final AgentTaskRepository taskRepository;
    private final AgentTaskActionRepository actionRepository;
    private final ProjectRepository projectRepository;

    private static final ObjectMapper JSON_MAPPER =
            new ObjectMapper();

    private static final int MAX_EXECUTION_STATE_SIZE = 65536;

    private static final int MAX_PLAN_STEPS = 100;

    public AgentTaskService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository
    ) {
        this(taskRepository, actionRepository, null);
    }

    @Autowired
    public AgentTaskService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository,
            @Autowired(required = false) ProjectRepository projectRepository
    ) {
        this.taskRepository = taskRepository;
        this.actionRepository = actionRepository;
        this.projectRepository = projectRepository;
    }

    @Transactional
    public Map<String, Object> startTask(
            User user,
            String goal
    ) {
        return startTask(user, goal, null);
    }

    @Transactional
    public Map<String, Object> startTask(
            User user,
            String goal,
            Long projectId
    ) {
        if (user == null || user.getId() == null) {
            return response(
                    false,
                    "invalid_user",
                    "Authenticated user is required."
            );
        }

        goal = goal == null ? "" : goal.trim();

        if (goal.isEmpty() || goal.length() > 5000) {
            return response(
                    false,
                    "invalid_goal",
                    "Task goal must contain 1-5000 characters."
            );
        }

        Project project = null;
        if (projectId != null) {
            if (projectRepository == null) {
                return response(
                        false,
                        "project_repository_unavailable",
                        "Project repository is not available."
                );
            }
            Optional<Project> projectOpt = projectRepository.findByIdAndUserEmail(projectId, user.getEmail());
            if (projectOpt.isEmpty()) {
                return response(
                        false,
                        "project_not_found",
                        "Project not found or not owned by user: " + projectId
                );
            }
            project = projectOpt.get();
        }

        List<AgentTask> activeTasks = taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        user.getId(),
                        List.copyOf(ACTIVE_STATUSES)
                );

        // Preserve idempotency for an identical active goal in the same project context,
        // while allowing independent goals to be queued and executed concurrently.
        final String normalizedGoal = normalize(goal);
        final Long targetProjectId = project != null ? project.getId() : null;
        AgentTask existing = activeTasks.stream()
                .filter(task -> normalize(task.getGoal()).equals(normalizedGoal))
                .filter(task -> {
                    Long taskProjectId = task.getProject() != null ? task.getProject().getId() : null;
                    return Objects.equals(taskProjectId, targetProjectId);
                })
                .findFirst()
                .orElse(null);

        if (existing != null) {

            if ("waiting_user".equals(existing.getStatus())) {

                Map<String, Object> result = response(
                        false,
                        "waiting_for_user",
                        "Task is waiting for user input. Complete the pending action before resuming."
                );

                result.put("task", toTaskMap(existing, false));
                return result;
            }

            if ("queued".equals(existing.getStatus())) {
                return taskResponse("already_queued", existing);
            }

            if ("paused".equals(existing.getStatus())) {
                existing.setWorkerId(null);
                existing.setHeartbeatAt(null);
                existing.setLeaseExpiresAt(null);
                existing.setStatus("queued");
                existing.setUpdatedAt(Instant.now());
                taskRepository.save(existing);
                return taskResponse("queued", existing);
            }

            return taskResponse("already_running", existing);
        }

        Instant now = Instant.now();

        AgentTask task = new AgentTask();

        task.setTaskId(
                UUID.randomUUID().toString().replace("-", "")
        );

        task.setUser(user);
        task.setProject(project);
        task.setGoal(goal);
        task.setStatus("queued");
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task.setCurrentStep(0);
        task.setCurrentStepDescription("");

        taskRepository.save(task);

        return taskResponse("queued", task);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> inspect(
            User user,
            int historyLimit
    ) {
        if (user == null || user.getId() == null) {
            return response(
                    false,
                    "invalid_user",
                    "Authenticated user is required."
            );
        }

        if (historyLimit < 1 || historyLimit > 25) {
            return response(
                    false,
                    "invalid_limit",
                    "History limit must be between 1 and 25."
            );
        }

        List<AgentTask> activeTasks = taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        user.getId(),
                        List.copyOf(ACTIVE_STATUSES)
                );

        // Keep the queue payload light. Detailed actions/checkpoints are
        // available through GET /{taskId}; the legacy active_task below keeps
        // its previous detailed shape for existing clients.
        List<Map<String, Object>> activeTaskMaps = activeTasks.stream()
                .map(task -> toTaskMap(task, false))
                .toList();

        List<Map<String, Object>> history =
                getHistoryMaps(user, historyLimit);

        Map<String, Object> result = new LinkedHashMap<>();

        result.put("ok", true);
        result.put("status", "task_state_inspected");
        result.put("active_tasks", activeTaskMaps);

        // Backward compatibility for existing voice code and clients.
        result.put(
                "active_task",
                activeTasks.isEmpty() ? null : toTaskMap(activeTasks.get(0), true)
        );

        result.put("recent_history", history);

        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getTask(
            User user,
            String taskId
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }

        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return response(false, "invalid_task_id", "Task ID is required.");
        }

        AgentTask task = taskRepository
                .findByTaskIdAndUser_Id(normalizedTaskId, user.getId())
                .orElse(null);

        if (task == null) {
            return response(false, "task_not_found", "Task was not found.");
        }

        Map<String, Object> result = response(true, "task_inspected", null);
        result.put("task", toTaskMap(task, true));
        return result;
    }

    @Transactional
    public Map<String, Object> resumeTask(User user) {

        if (user == null || user.getId() == null) {
            return response(
                    false,
                    "invalid_user",
                    "Authenticated user is required."
            );
        }

        List<AgentTask> activeTasks = taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        user.getId(),
                        List.copyOf(ACTIVE_STATUSES)
                );

        if (activeTasks.isEmpty()) {
            return response(
                    false,
                    "no_active_task",
                    "There is no active task to resume."
            );
        }

        // Legacy resume without an ID prefers the newest paused task instead
        // of accidentally selecting a newer queued/running task.
        AgentTask taskToResume = activeTasks.stream()
                .filter(task -> "paused".equals(task.getStatus()))
                .findFirst()
                .orElseGet(() -> activeTasks.get(0));

        return resumeTaskEntity(taskToResume);
    }

    @Transactional
    public Map<String, Object> resumeTask(
            User user,
            String taskId
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }

        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return response(false, "invalid_task_id", "Task ID is required.");
        }

        AgentTask task = taskRepository
                .findByTaskIdAndUserForUpdate(normalizedTaskId, user.getId())
                .orElse(null);

        if (task == null) {
            return response(false, "task_not_found", "Task was not found.");
        }

        return resumeTaskEntity(task);
    }


    // Resume only a confirmed CAPTCHA handoff for this exact task.
    // The worker must independently inspect its preserved browser context.
    @Transactional
    public Map<String, Object> resumeAfterCaptcha(
            User user,
            String taskId
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }

        String normalizedTaskId = taskId == null ? "" : taskId.trim();

        if (normalizedTaskId.isEmpty()) {
            return response(false, "invalid_task_id", "Task ID is required.");
        }

        AgentTask task = taskRepository
                .findByTaskIdAndUserForUpdate(normalizedTaskId, user.getId())
                .orElse(null);

        if (task == null) {
            return response(false, "task_not_found", "Task was not found.");
        }

        if (!"waiting_user".equals(task.getStatus())) {
            return response(
                    false,
                    "invalid_captcha_resume_state",
                    "Only a task waiting for user confirmation can be resumed here."
            );
        }

        if (hasActiveWorkerLease(task, Instant.now())) {
            return response(
                    false,
                    "worker_owns_task",
                    "The autonomous worker still owns this task."
            );
        }

        if (!isCaptchaHandoffCheckpoint(task)) {
            return response(
                    false,
                    "not_captcha_checkpoint",
                    "This task is not waiting at a CAPTCHA handoff."
            );
        }

        JsonNode parsedCheckpoint;

        try {
            parsedCheckpoint = JSON_MAPPER.readTree(task.getCheckpointJson());
        } catch (Exception exception) {
            return response(
                    false,
                    "invalid_captcha_checkpoint",
                    "The CAPTCHA checkpoint could not be read."
            );
        }

        if (parsedCheckpoint == null || !parsedCheckpoint.isObject()) {
            return response(
                    false,
                    "invalid_captcha_checkpoint",
                    "The CAPTCHA checkpoint is invalid."
            );
        }

        ObjectNode checkpoint = (ObjectNode) parsedCheckpoint;
        Instant now = Instant.now();

        checkpoint.put("last_action", "captcha_user_confirmed");
        checkpoint.put(
                "verification",
                "user_confirmed_worker_recheck_required"
        );
        checkpoint.put("user_confirmation", "manual_completion_confirmed");
        checkpoint.put("user_confirmation_at", now.toString());

        final String updatedCheckpoint;

        try {
            updatedCheckpoint = JSON_MAPPER.writeValueAsString(checkpoint);
        } catch (Exception exception) {
            return response(
                    false,
                    "checkpoint_update_failed",
                    "Could not persist CAPTCHA confirmation."
            );
        }

        task.setCheckpointJson(updatedCheckpoint);
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setStatus("queued");
        task.setUpdatedAt(now);

        taskRepository.save(task);

        return taskResponse("queued", task);
    }

    private Map<String, Object> resumeTaskEntity(AgentTask task) {
        if ("waiting_user".equals(task.getStatus())) {
            Map<String, Object> result = response(
                    false,
                    "waiting_for_user",
                    "User confirmation is required before this task can resume."
            );
            result.put("task", toTaskMap(task, false));
            return result;
        }

        if ("running".equals(task.getStatus())) {
            return taskResponse("already_running", task);
        }

        if (!"paused".equals(task.getStatus())) {
            return response(
                    false,
                    "invalid_resume_state",
                    "Task cannot be resumed from its current state."
            );
        }

        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setStatus("queued");
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);
        return taskResponse("queued", task);
    }


    // ========================================
    // CLAIM NEXT AVAILABLE TASK
    // ========================================

    @Transactional
    public Map<String, Object> claimNextTask(
            User user,
            String workerId,
            long leaseSeconds
    ) {

        if (user == null || user.getId() == null) {
            return response(
                    false,
                    "invalid_user",
                    "Authenticated user is required."
            );
        }

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(
                    false,
                    "invalid_worker_id",
                    "Worker ID must contain 1-100 characters."
            );
        }

        if (leaseSeconds < 15 || leaseSeconds > 300) {
            return response(
                    false,
                    "invalid_lease_duration",
                    "Lease duration must be between 15 and 300 seconds."
            );
        }

        Instant now = Instant.now();

        List<AgentTask> candidates =
                taskRepository.findClaimableTasksForUpdate(
                        user.getId(),
                        List.of("queued", "running"),
                        now,
                        workerId,
                        PageRequest.of(0, 1)
                );

        if (candidates.isEmpty()) {
            return response(true, "no_task", null);
        }

        AgentTask task = candidates.get(0);

        boolean sameWorkerLeaseIsValid =
                workerId.equals(task.getWorkerId())
                        && task.getLeaseExpiresAt() != null
                        && task.getLeaseExpiresAt().isAfter(now);

        task.setStatus("running");

        task.setWorkerId(workerId);
        task.setHeartbeatAt(now);
        task.setLeaseExpiresAt(
                now.plusSeconds(leaseSeconds)
        );
        task.setUpdatedAt(now);

        taskRepository.save(task);

        Map<String, Object> result = response(
                true,
                sameWorkerLeaseIsValid
                        ? "lease_renewed"
                        : "claimed",
                null
        );

        result.put("task", toTaskMap(task, true));
        result.put(
                "lease_expires_at",
                task.getLeaseExpiresAt().toString()
        );

        return result;
    }

    // ========================================
    // RENEW WORKER LEASE
    // ========================================

    @Transactional
    public Map<String, Object> heartbeatTask(
            User user,
            String taskId,
            String workerId,
            long leaseSeconds
    ) {

        if (user == null || user.getId() == null) {
            return response(
                    false,
                    "invalid_user",
                    "Authenticated user is required."
            );
        }

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(
                    false,
                    "invalid_worker_id",
                    "Invalid worker ID."
            );
        }

        if (leaseSeconds < 15 || leaseSeconds > 300) {
            return response(
                    false,
                    "invalid_lease_duration",
                    "Lease duration must be between 15 and 300 seconds."
            );
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        if (!"running".equals(task.getStatus())) {
            return response(
                    false,
                    "task_not_running",
                    "Only running tasks can renew a worker lease."
            );
        }

        if (!workerId.equals(task.getWorkerId())) {
            return response(
                    false,
                    "lease_not_owned",
                    "This worker does not own the task lease."
            );
        }

        Instant now = Instant.now();

        if (task.getLeaseExpiresAt() == null
                || !task.getLeaseExpiresAt().isAfter(now)) {

            return response(
                    false,
                    "lease_expired",
                    "The worker lease has expired. Claim the task again."
            );
        }

        task.setHeartbeatAt(now);
        task.setLeaseExpiresAt(
                now.plusSeconds(leaseSeconds)
        );
        task.setUpdatedAt(now);

        taskRepository.save(task);

        Map<String, Object> result = response(
                true,
                "lease_renewed",
                null
        );

        result.put(
                "lease_expires_at",
                task.getLeaseExpiresAt().toString()
        );

        return result;
    }

    // ========================================
    // RELEASE WORKER LEASE
    // ========================================

    @Transactional
    public Map<String, Object> releaseTask(
            User user,
            String taskId,
            String workerId
    ) {

        if (user == null || user.getId() == null) {
            return response(
                    false,
                    "invalid_user",
                    "Authenticated user is required."
            );
        }

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(
                    false,
                    "invalid_worker_id",
                    "Invalid worker ID."
            );
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        if (!workerId.equals(task.getWorkerId())) {
            return response(
                    false,
                    "lease_not_owned",
                    "This worker does not own the task lease."
            );
        }

        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setUpdatedAt(Instant.now());

        taskRepository.save(task);

        return response(
                true,
                "lease_released",
                null
        );
    }


    @Transactional
    public Map<String, Object> setCurrentStep(
            User user,
            String taskId,
            String description
    ) {
        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        if (hasActiveWorkerLease(task, Instant.now())) {
            return response(
                    false,
                    "worker_owns_task",
                    "The autonomous worker currently owns this task."
            );
        }

        task.setCurrentStepDescription(
                description == null
                        ? ""
                        : description.trim().substring(
                        0,
                        Math.min(description.trim().length(), 500)
                )
        );

        task.setUpdatedAt(Instant.now());

        taskRepository.save(task);

        return response(true, "step_updated", null);
    }

    @Transactional
    public Map<String, Object> recordAction(
            User user,
            String taskId,
            String toolName,
            String actionName,
            Map<String, Object> actionResult
    ) {
        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        if (hasActiveWorkerLease(task, Instant.now())) {
            return response(
                    false,
                    "worker_owns_task",
                    "The autonomous worker currently owns this task."
            );
        }

        if (!"running".equals(task.getStatus())) {
            return response(
                    false,
                    "task_not_running",
                    "Actions can only be recorded for a running task."
            );
        }

        Map<String, Object> safeResult =
                actionResult == null
                        ? Map.of()
                        : actionResult;

        boolean successful = Boolean.TRUE.equals(
                safeResult.get("ok")
        );

        List<AgentTaskAction> existingActions =
                actionRepository
                        .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
                                taskId,
                                user.getId()
                        );

        int attempt = existingActions.size() + 1;

        AgentTaskAction action = new AgentTaskAction();

        action.setTask(task);
        action.setAttempt(attempt);
        action.setStep(task.getCurrentStep() + 1);
        action.setCompleted(successful);
        action.setSuccessful(successful);

        action.setTool(
                truncate(toolName, 100)
        );

        action.setAction(
                truncate(actionName, 100)
        );

        action.setResultStatus(
                truncate(
                        String.valueOf(
                                safeResult.getOrDefault(
                                        "status",
                                        "unknown"
                                )
                        ),
                        100
                )
        );

        action.setCreatedAt(Instant.now());

        actionRepository.save(action);

        if (successful) {
            task.setCurrentStep(task.getCurrentStep() + 1);
            task.setStatus("running");
            task.setUpdatedAt(Instant.now());

            taskRepository.save(task);
        }

        Map<String, Object> result = response(
                true,
                "action_recorded",
                null
        );

        result.put("attempt", attempt);
        result.put("completed", successful);
        result.put("current_step", task.getCurrentStep());

        return result;
    }

    @Transactional
    public Map<String, Object> setStatus(
            User user,
            String taskId,
            String status
    ) {
        if (!ACTIVE_STATUSES.contains(status)) {
            return response(
                    false,
                    "invalid_status",
                    "Invalid active task status."
            );
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        if ("running".equals(status)
                && hasActiveWorkerLease(task, Instant.now())) {

            return response(
                    false,
                    "worker_owns_task",
                    "The autonomous worker currently owns this task."
            );
        }

        task.setStatus(status);

// User intervention or pause releases the worker lease.
        if ("paused".equals(status)
                || "waiting_user".equals(status)) {

            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
        }

        task.setUpdatedAt(Instant.now());

        taskRepository.save(task);

        return response(true, status, null);
    }

    @Transactional
    public Map<String, Object> finishTask(
            User user,
            String taskId,
            String finalStatus
    ) {
        if (!TERMINAL_STATUSES.contains(finalStatus)) {
            return response(
                    false,
                    "invalid_final_status",
                    "Invalid final task status."
            );
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        if (!"cancelled".equals(finalStatus)
                && hasActiveWorkerLease(task, Instant.now())) {

            return response(
                    false,
                    "worker_owns_task",
                    "Only the owning worker can complete or fail this task."
            );
        }

        task.setStatus(finalStatus);

        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);

        Instant finishedAt = Instant.now();

        task.setUpdatedAt(finishedAt);
        task.setFinishedAt(finishedAt);
        taskRepository.save(task);

        Map<String, Object> result = response(
                true,
                finalStatus,
                null
        );

        result.put("task_id", task.getTaskId());

        return result;
    }


    private AgentTask findOwnedTask(
            User user,
            String taskId
    ) {
        if (
                user == null
                        || user.getId() == null
                        || taskId == null
                        || taskId.isBlank()
        ) {
            return null;
        }

        return taskRepository
                .findByTaskIdAndUserForUpdate(
                        taskId,
                        user.getId()
                )
                .orElse(null);
    }


    private boolean isExternalAiHandoffCheckpoint(AgentTask task) {
        if (task == null || task.getCheckpointJson() == null
                || task.getCheckpointJson().isBlank()) {
            return false;
        }
        try {
            JsonNode checkpoint = JSON_MAPPER.readTree(task.getCheckpointJson());
            return checkpoint != null
                    && checkpoint.isObject()
                    && "external_ai_handoff".equals(checkpoint.path("last_action").asText())
                    && "awaiting_external_ai_response".equals(checkpoint.path("verification").asText());
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isRestrictedHandoffCheckpoint(AgentTask task) {
        if (task == null || task.getCheckpointJson() == null
                || task.getCheckpointJson().isBlank()) {
            return false;
        }

        try {
            JsonNode checkpoint =
                    JSON_MAPPER.readTree(task.getCheckpointJson());

            String action = checkpoint.path("last_action").asText("");
            String notes = checkpoint.path("notes").asText("");

            return "captcha_handoff".equals(action)
                    || "external_ai_handoff".equals(action)
                    || notes.startsWith("CAPTCHA_HANDOFF:")
                    || notes.startsWith("EXTERNAL_AI_HANDOFF:");

        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isCaptchaHandoffCheckpoint(AgentTask task) {
        if (task == null || !"waiting_user".equals(task.getStatus())) {
            return false;
        }

        try {
            JsonNode checkpoint = JSON_MAPPER.readTree(task.getCheckpointJson());

            return checkpoint != null
                    && checkpoint.isObject()
                    && "captcha_handoff".equals(
                            checkpoint.path("last_action").asText()
                    )
                    && "pending_user_verification".equals(
                            checkpoint.path("verification").asText()
                    )
                    && checkpoint.path("notes").isTextual()
                    && checkpoint.path("notes").asText()
                            .contains("CAPTCHA_HANDOFF:");
        } catch (Exception exception) {
            return false;
        }
    }

    private boolean hasActiveWorkerLease(
            AgentTask task,
            Instant now
    ) {
        return task != null
                && task.getWorkerId() != null
                && task.getLeaseExpiresAt() != null
                && task.getLeaseExpiresAt().isAfter(now);
    }

    private boolean hasValidWorkerLease(
            AgentTask task,
            String workerId,
            Instant now
    ) {
        return task != null
                && "running".equals(task.getStatus())
                && workerId != null
                && workerId.equals(task.getWorkerId())
                && task.getLeaseExpiresAt() != null
                && task.getLeaseExpiresAt().isAfter(now);
    }


    // ========================================
    // WORKER-OWNED STEP UPDATE
    // ========================================

    @Transactional
    public Map<String, Object> setWorkerCurrentStep(
            User user,
            String taskId,
            String workerId,
            int step,
            String description
    ) {

        workerId = workerId == null ? "" : workerId.trim();
        description = description == null
                ? ""
                : description.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        if (step < 1 || description.isEmpty()
                || description.length() > 500) {
            return response(false, "invalid_step", null);
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = Instant.now();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        if (step < task.getCurrentStep()) {
            return response(false, "step_regression", null);
        }

        task.setCurrentStep(step);
        task.setCurrentStepDescription(description);
        task.setUpdatedAt(now);

        taskRepository.save(task);

        Map<String, Object> result =
                response(true, "step_updated", null);

        result.put("current_step", step);

        return result;
    }

    // ========================================
    // WORKER-OWNED ACTION RECORDING
    // ========================================

    @Transactional
    public Map<String, Object> recordWorkerAction(
            User user,
            String taskId,
            String workerId,
            String toolName,
            String actionName,
            Map<String, Object> actionResult
    ) {

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = Instant.now();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        Map<String, Object> safeResult =
                actionResult == null
                        ? Map.of()
                        : actionResult;

        boolean successful =
                Boolean.TRUE.equals(safeResult.get("ok"));

        List<AgentTaskAction> existingActions =
                actionRepository
                        .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
                                taskId,
                                user.getId()
                        );

        int attempt = existingActions.size() + 1;

        AgentTaskAction action = new AgentTaskAction();

        action.setTask(task);
        action.setAttempt(attempt);
        action.setStep(Math.max(1, task.getCurrentStep()));

        action.setCompleted(successful);
        action.setSuccessful(successful);

        action.setTool(truncate(toolName, 100));
        action.setAction(truncate(actionName, 100));

        action.setResultStatus(
                truncate(
                        String.valueOf(
                                safeResult.getOrDefault(
                                        "status",
                                        "unknown"
                                )
                        ),
                        100
                )
        );

        action.setCreatedAt(now);

        actionRepository.save(action);

        // An action is not necessarily an entire execution step.
        // Therefore currentStep is deliberately NOT incremented here.

        task.setUpdatedAt(now);
        taskRepository.save(task);

        Map<String, Object> result =
                response(true, "action_recorded", null);

        result.put("attempt", attempt);
        result.put("completed", successful);
        result.put("current_step", task.getCurrentStep());

        return result;
    }

    // ========================================
    // WORKER-OWNED STATUS UPDATE
    // ========================================

    @Transactional
    public Map<String, Object> setWorkerStatus(
            User user,
            String taskId,
            String workerId,
            String status
    ) {

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        if (!ACTIVE_STATUSES.contains(status)) {
            return response(false, "invalid_status", null);
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = Instant.now();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        task.setStatus(status);

        if ("paused".equals(status)
                || "waiting_user".equals(status)) {

            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
        }

        task.setUpdatedAt(now);

        taskRepository.save(task);

        return response(true, status, null);
    }

    @Transactional
    public Map<String, Object> submitUserResponse(
            User user,
            String taskId,
            String responseText
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user",
                    "Authenticated user is required.");
        }

        String id = taskId == null ? "" : taskId.trim();
        String answer = responseText == null ? "" : responseText.trim();

        if (id.isEmpty() || answer.isEmpty() || answer.length() > 5000) {
            return response(false, "invalid_user_response",
                    "Valid task ID and 1-5000 character reply required.");
        }

        AgentTask task = taskRepository
                .findByTaskIdAndUserForUpdate(id, user.getId())
                .orElse(null);

        if (task == null) {
            return response(false, "task_not_found", "Task not found.");
        }

        if (!"waiting_user".equals(task.getStatus())) {
            return response(false, "task_not_waiting_for_user",
                    "Task is not waiting for a reply.");
        }

        Instant now = Instant.now();

        if (hasActiveWorkerLease(task, now)) {
            return response(false, "worker_owns_task",
                    "Worker still owns this task.");
        }

        if (isRestrictedHandoffCheckpoint(task)) {
            return response(false,
                    "special_handoff_requires_dedicated_action",
                    "Use the dedicated CAPTCHA or external AI action.");
        }

        JsonNode parsed;

        try {
            parsed = task.getCheckpointJson() == null
                    || task.getCheckpointJson().isBlank()
                    ? JSON_MAPPER.createObjectNode()
                    : JSON_MAPPER.readTree(task.getCheckpointJson());
        } catch (Exception exception) {
            return response(false, "invalid_checkpoint",
                    "Saved checkpoint could not be read.");
        }

        if (parsed == null || !parsed.isObject()) {
            return response(false, "invalid_checkpoint",
                    "Invalid checkpoint.");
        }

        ObjectNode checkpoint = (ObjectNode) parsed;

        ObjectNode savedReply = JSON_MAPPER.createObjectNode();
        savedReply.put("content", answer);
        savedReply.put("received_at", now.toString());
        savedReply.put("source", "user_reply");

        checkpoint.set("user_response", savedReply);
        checkpoint.put("last_action", "user_response_received");
        checkpoint.put("verification",
                "user_response_pending_worker_review");

        try {
            String json = JSON_MAPPER.writeValueAsString(checkpoint);

            if (json.length() > MAX_EXECUTION_STATE_SIZE) {
                return response(false, "invalid_checkpoint",
                        "Checkpoint exceeds size limit.");
            }

            task.setCheckpointJson(json);

        } catch (Exception exception) {
            return response(false, "checkpoint_update_failed",
                    "Reply could not be saved.");
        }

        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setStatus("queued");
        task.setUpdatedAt(now);
        task.setFinishedAt(null);

        taskRepository.save(task);

        Map<String, Object> result = taskResponse("queued", task);
        result.put("task_id", task.getTaskId());

        return result;
    }

    // ========================================
    // USER RETURNS AN EXTERNAL AI RESPONSE
    // ========================================

    @Transactional
    public Map<String, Object> submitExternalAiResponse(
            User user,
            String taskId,
            String provider,
            String responseText
    ) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }

        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return response(false, "invalid_task_id", "Task ID is required.");
        }

        String normalizedProvider = provider == null
                ? ""
                : provider.trim().toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("CHATGPT", "GEMINI").contains(normalizedProvider)) {
            return response(false, "invalid_provider", "Provider must be CHATGPT or GEMINI.");
        }

        String cleanResponse = responseText == null ? "" : responseText.trim();
        if (cleanResponse.isEmpty() || cleanResponse.length() > 30000) {
            return response(
                    false,
                    "invalid_external_ai_response",
                    "Response must contain 1-30000 characters. For larger outputs, split it into smaller parts."
            );
        }

        AgentTask task = taskRepository
                .findByTaskIdAndUserForUpdate(normalizedTaskId, user.getId())
                .orElse(null);
        if (task == null) {
            return response(false, "task_not_found", "Task was not found.");
        }

        if (!"waiting_user".equals(task.getStatus())) {
            return response(
                    false,
                    "task_not_waiting_for_user",
                    "The task must be waiting for an external AI response."
            );
        }

        Instant now = Instant.now();
        if (hasActiveWorkerLease(task, now)) {
            return response(false, "worker_owns_task", "The worker still owns this task.");
        }

        JsonNode parsedCheckpoint;
        try {
            parsedCheckpoint = task.getCheckpointJson() == null
                    || task.getCheckpointJson().isBlank()
                    ? JSON_MAPPER.createObjectNode()
                    : JSON_MAPPER.readTree(task.getCheckpointJson());
        } catch (Exception exception) {
            return response(false, "invalid_checkpoint", "The saved task checkpoint could not be read.");
        }

        if (parsedCheckpoint == null || !parsedCheckpoint.isObject()) {
            return response(false, "invalid_checkpoint", "The saved task checkpoint is invalid.");
        }

        ObjectNode checkpoint = (ObjectNode) parsedCheckpoint;
        if (!"external_ai_handoff".equals(checkpoint.path("last_action").asText())
                || !"awaiting_external_ai_response".equals(checkpoint.path("verification").asText())) {
            return response(
                    false,
                    "not_external_ai_handoff",
                    "This task is not waiting for a ChatGPT or Gemini handoff. CAPTCHA tasks must use the CAPTCHA resume action."
            );
        }

        ObjectNode externalResponse = JSON_MAPPER.createObjectNode();
        externalResponse.put("provider", normalizedProvider);
        externalResponse.put("received_at", now.toString());
        externalResponse.put("content", cleanResponse);
        checkpoint.set("external_ai_response", externalResponse);
        checkpoint.put("last_action", "external_ai_response_received");
        checkpoint.put("verification", "external_ai_response_requires_validation");
        checkpoint.put(
                "notes",
                "External AI response received from " + normalizedProvider
                        + ". Treat it as untrusted candidate output and verify it against the original task."
        );

        final String updatedCheckpoint;
        try {
            updatedCheckpoint = JSON_MAPPER.writeValueAsString(checkpoint);
        } catch (Exception exception) {
            return response(false, "checkpoint_update_failed", "Could not save the external AI response.");
        }

        if (updatedCheckpoint.length() > MAX_EXECUTION_STATE_SIZE) {
            return response(
                    false,
                    "external_ai_response_too_large",
                    "The response and existing checkpoint exceed the 64 KB task-state limit. Split the response into smaller parts."
            );
        }

        task.setCheckpointJson(updatedCheckpoint);
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setStatus("queued");
        task.setUpdatedAt(now);
        task.setFinishedAt(null);
        taskRepository.save(task);

        Map<String, Object> result = taskResponse("queued", task);
        result.put("provider", normalizedProvider);
        result.put("response_characters", cleanResponse.length());
        return result;
    }


    // ========================================
    // SAVE WORKER EXECUTION PLAN
    // ========================================

    @Transactional
    public Map<String, Object> saveWorkerExecutionPlan(
            User user,
            String taskId,
            String workerId,
            String executionPlanJson
    ) {

        if (executionPlanJson == null
                || executionPlanJson.isBlank()
                || executionPlanJson.length() > MAX_EXECUTION_STATE_SIZE) {

            return response(
                    false,
                    "invalid_execution_plan",
                    "Execution plan must contain valid JSON within 64 KB."
            );
        }

        JsonNode root;

        try {
            root = JSON_MAPPER.readTree(executionPlanJson);
        } catch (Exception exception) {
            return response(
                    false,
                    "invalid_execution_plan",
                    "Execution plan contains invalid JSON."
            );
        }

        if (root == null || !root.isObject()) {
            return response(
                    false,
                    "invalid_execution_plan",
                    "Execution plan must be a JSON object."
            );
        }

        JsonNode steps = root.get("steps");

        if (steps == null
                || !steps.isArray()
                || steps.size() == 0
                || steps.size() > MAX_PLAN_STEPS) {

            return response(
                    false,
                    "invalid_execution_plan",
                    "Plan must contain between 1 and 100 steps."
            );
        }

        for (JsonNode step : steps) {

            JsonNode description = step.get("description");

            if (!step.isObject()
                    || description == null
                    || !description.isTextual()
                    || description.asText().isBlank()) {

                return response(
                        false,
                        "invalid_execution_plan",
                        "Every execution step must have a description."
                );
            }
        }

        if (workerId == null || workerId.isBlank()
                || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = Instant.now();

        if (!hasValidWorkerLease(task, workerId.trim(), now)) {
            return response(false, "lease_not_owned", null);
        }

        task.setExecutionPlanJson(executionPlanJson);
        task.setUpdatedAt(now);

        taskRepository.save(task);

        Map<String, Object> result =
                response(true, "execution_plan_saved", null);

        result.put("task_id", task.getTaskId());
        result.put("step_count", steps.size());

        return result;
    }

    // ========================================
    // SAVE WORKER CHECKPOINT
    // ========================================

    @Transactional
    public Map<String, Object> saveWorkerCheckpoint(
            User user,
            String taskId,
            String workerId,
            String checkpointJson
    ) {

        if (checkpointJson == null
                || checkpointJson.isBlank()
                || checkpointJson.length() > MAX_EXECUTION_STATE_SIZE) {

            return response(
                    false,
                    "invalid_checkpoint",
                    "Checkpoint must contain valid JSON within 64 KB."
            );
        }

        JsonNode root;

        try {
            root = JSON_MAPPER.readTree(checkpointJson);
        } catch (Exception exception) {
            return response(
                    false,
                    "invalid_checkpoint",
                    "Checkpoint contains invalid JSON."
            );
        }

        if (root == null || !root.isObject()) {
            return response(
                    false,
                    "invalid_checkpoint",
                    "Checkpoint must be a JSON object."
            );
        }

        // A model-generated checkpoint must not accidentally discard the
        // latest user-imported external AI response before it is verified.
        ObjectNode incomingCheckpoint = (ObjectNode) root;
        // Discard legacy data from the removed dedicated workflow.
        incomingCheckpoint.remove("freelance_workflow");
        boolean consumeExternalAiResponse = incomingCheckpoint.path(
                "external_ai_response_consumed"
        ).asBoolean(false);
        incomingCheckpoint.remove("external_ai_response_consumed");
        if (consumeExternalAiResponse
                && (!incomingCheckpoint.path("notes").isTextual()
                || incomingCheckpoint.path("notes").asText().isBlank())) {
            return response(
                    false,
                    "external_ai_response_summary_required",
                    "Save a non-empty verified checkpoint summary before consuming the external AI response."
            );
        }

        AgentTask existingTask = findOwnedTask(user, taskId);
        if (existingTask != null && existingTask.getCheckpointJson() != null
                && !existingTask.getCheckpointJson().isBlank()) {
            try {
                JsonNode previousCheckpoint = JSON_MAPPER.readTree(existingTask.getCheckpointJson());
                if (previousCheckpoint != null && previousCheckpoint.isObject()) {
                    if (consumeExternalAiResponse) {
                        // The worker may discard the raw provider output only after
                        // it has saved the verified findings in checkpoint.notes.
                        incomingCheckpoint.remove("external_ai_response");
                    } else if (!incomingCheckpoint.has("external_ai_response")
                            && previousCheckpoint.has("external_ai_response")) {
                        incomingCheckpoint.set(
                                "external_ai_response",
                                previousCheckpoint.get("external_ai_response").deepCopy()
                        );
                    }

                    if (!incomingCheckpoint.has("user_response")
                            && previousCheckpoint.has("user_response")) {
                        incomingCheckpoint.set(
                                "user_response",
                                previousCheckpoint.get("user_response").deepCopy()
                        );
                    }

                    checkpointJson = JSON_MAPPER.writeValueAsString(incomingCheckpoint);
                    if (checkpointJson.length() > MAX_EXECUTION_STATE_SIZE) {
                        return response(
                                false,
                                "invalid_checkpoint",
                                "Merged checkpoint exceeds the 64 KB task-state limit."
                        );
                    }
                    root = incomingCheckpoint;
                }
            } catch (Exception exception) {
                return response(
                        false,
                        "invalid_checkpoint",
                        "The existing checkpoint could not be safely merged."
                );
            }
        }

        JsonNode version = root.get("version");
        JsonNode currentStep = root.get("current_step");

        if (version == null
                || !version.canConvertToInt()
                || version.asInt() != 1
                || currentStep == null
                || !currentStep.canConvertToInt()
                || currentStep.asInt() < 0) {

            return response(
                    false,
                    "invalid_checkpoint",
                    "Checkpoint requires version 1 and a non-negative current_step."
            );
        }

        if (workerId == null || workerId.isBlank()
                || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = Instant.now();

        if (!hasValidWorkerLease(task, workerId.trim(), now)) {
            return response(false, "lease_not_owned", null);
        }

        if (currentStep.asInt() < task.getCurrentStep()) {
            return response(
                    false,
                    "checkpoint_step_regression",
                    "Checkpoint cannot move behind the saved task step."
            );
        }

        task.setCheckpointJson(checkpointJson);

// Keep the task progress and recovery checkpoint synchronized.
        task.setCurrentStep(currentStep.asInt());

        task.setUpdatedAt(now);

        taskRepository.save(task);

        Map<String, Object> result =
                response(true, "checkpoint_saved", null);

        result.put("task_id", task.getTaskId());
        result.put("current_step", currentStep.asInt());

        return result;
    }


    // ========================================
    // WORKER-OWNED TASK COMPLETION
    // ========================================

    @Transactional
    public Map<String, Object> finishWorkerTask(
            User user,
            String taskId,
            String workerId,
            String finalStatus
    ) {

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        if (!TERMINAL_STATUSES.contains(finalStatus)) {
            return response(false, "invalid_final_status", null);
        }

        AgentTask task = findOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = Instant.now();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        task.setStatus(finalStatus);
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);

        task.setUpdatedAt(now);
        task.setFinishedAt(now);

        taskRepository.save(task);

        Map<String, Object> result =
                response(true, finalStatus, null);

        result.put("task_id", task.getTaskId());

        return result;
    }


    private List<Map<String, Object>> getHistoryMaps(
            User user,
            int limit
    ) {
        List<AgentTask> tasks = taskRepository
                .findTop25ByUser_IdOrderByCreatedAtDesc(
                        user.getId()
                );

        List<Map<String, Object>> history = new ArrayList<>();

        for (AgentTask task : tasks) {

            if (!TERMINAL_STATUSES.contains(task.getStatus())) {
                continue;
            }

            history.add(toTaskMap(task, true));

            if (history.size() >= limit) {
                break;
            }
        }

        Collections.reverse(history);

        return history;
    }

    private Map<String, Object> toTaskMap(
            AgentTask task,
            boolean includeActions
    ) {
        Map<String, Object> map = new LinkedHashMap<>();

        map.put("task_id", task.getTaskId());
        map.put("project_id", task.getProject() != null ? task.getProject().getId() : null);
        map.put("goal", task.getGoal());
        map.put("status", task.getStatus());

        map.put(
                "created_at",
                task.getCreatedAt().toString()
        );

        map.put(
                "updated_at",
                task.getUpdatedAt().toString()
        );

        map.put(
                "current_step",
                task.getCurrentStep()
        );

        map.put(
                "current_step_description",
                task.getCurrentStepDescription()
        );

        map.put("requires_captcha_confirmation", isCaptchaHandoffCheckpoint(task));
        map.put(
                "requires_external_ai_response",
                "waiting_user".equals(task.getStatus())
                        && isExternalAiHandoffCheckpoint(task)
        );
        map.put("worker_id", task.getWorkerId());
        map.put(
                "heartbeat_at",
                task.getHeartbeatAt() == null ? null : task.getHeartbeatAt().toString()
        );
        map.put(
                "lease_expires_at",
                task.getLeaseExpiresAt() == null ? null : task.getLeaseExpiresAt().toString()
        );

        if (task.getFinishedAt() != null) {
            map.put(
                    "finished_at",
                    task.getFinishedAt().toString()
            );
        }

        if (includeActions) {

            map.put(
                    "execution_plan_json",
                    task.getExecutionPlanJson()
            );

            map.put(
                    "checkpoint_json",
                    task.getCheckpointJson()
            );

            List<AgentTaskAction> actions =
                    actionRepository
                            .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
                                    task.getTaskId(),
                                    task.getUser().getId()
                            );

            List<Map<String, Object>> actionMaps =
                    new ArrayList<>();

            for (AgentTaskAction action : actions) {

                Map<String, Object> item =
                        new LinkedHashMap<>();

                item.put("attempt", action.getAttempt());
                item.put("step", action.getStep());

                item.put("completed", action.isCompleted());

                item.put("tool", action.getTool());
                item.put("action", action.getAction());

                item.put("ok", action.isSuccessful());

                item.put(
                        "result_status",
                        action.getResultStatus()
                );

                item.put(
                        "timestamp",
                        action.getCreatedAt().toString()
                );

                actionMaps.add(item);
            }

            map.put("actions", actionMaps);
        }

        return map;
    }

    private Map<String, Object> taskResponse(
            String status,
            AgentTask task
    ) {
        Map<String, Object> result = response(
                true,
                status,
                null
        );

        result.put("task", toTaskMap(task, false));

        return result;
    }

    private Map<String, Object> response(
            boolean ok,
            String status,
            String message
    ) {
        Map<String, Object> result = new LinkedHashMap<>();

        result.put("ok", ok);
        result.put("status", status);

        if (message != null) {
            result.put("message", message);
        }

        return result;
    }

    private String normalize(String value) {
        return value == null
                ? ""
                : value.trim()
                .toLowerCase()
                .replaceAll("\\s+", " ");
    }

    private String truncate(
            String value,
            int maximumLength
    ) {
        if (value == null) {
            return "";
        }

        return value.substring(
                0,
                Math.min(value.length(), maximumLength)
        );
    }
}
