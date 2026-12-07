
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.Conversation;
import com.aiforge.backend.entity.Message;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ConversationRepository;
import com.aiforge.backend.repository.MessageRepository;
import com.aiforge.backend.repository.ProjectRepository;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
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
    private final ProjectFileLeaseService projectFileLeaseService;
    private final ConversationRepository conversationRepository;
    private final MessageRepository messageRepository;

    @Autowired(required = false)
    private com.aiforge.backend.repository.ApprovalRequestRepository approvalRequestRepository;

    @Autowired(required = false)
    private EngineeringPolicyService engineeringPolicyService;

    @Autowired(required = false)
    private ApprovalGateService approvalGateService;

    @Autowired(required = false)
    private WorkspaceSessionService workspaceSessionService;

    @Autowired(required = false)
    private AutonomyClassificationService autonomyClassificationService;

    private static final ObjectMapper JSON_MAPPER =
            new ObjectMapper();

    private static final int MAX_EXECUTION_STATE_SIZE = 65536;

    private static final int MAX_PLAN_STEPS = 100;

    public AgentTaskService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository
    ) {
        this(taskRepository, actionRepository, null, null, null, null);
    }

    public AgentTaskService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository,
            ProjectRepository projectRepository
    ) {
        this(taskRepository, actionRepository, projectRepository, null, null, null);
    }

    public AgentTaskService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository,
            ProjectRepository projectRepository,
            ProjectFileLeaseService projectFileLeaseService
    ) {
        this(taskRepository, actionRepository, projectRepository, projectFileLeaseService, null, null);
    }

    @Autowired
    public AgentTaskService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository,
            @Autowired(required = false) ProjectRepository projectRepository,
            ProjectFileLeaseService projectFileLeaseService,
            @Autowired(required = false) ConversationRepository conversationRepository,
            @Autowired(required = false) MessageRepository messageRepository
    ) {
        this.taskRepository = taskRepository;
        this.actionRepository = actionRepository;
        this.projectRepository = projectRepository;
        this.projectFileLeaseService = projectFileLeaseService;
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
    }

    private void trySetLockTimeout() {
        if (projectFileLeaseService == null) {
            throw new IllegalStateException("Database lock timeout is unavailable: ProjectFileLeaseService dependency is required");
        }
        projectFileLeaseService.trySetLockTimeout();
    }

    private Instant getCurrentTime() {
        if (projectFileLeaseService == null) {
            throw new IllegalStateException("Database clock is unavailable: ProjectFileLeaseService dependency is required");
        }
        return projectFileLeaseService.getCurrentTime();
    }

    private void cleanupTaskFileLeases(AgentTask task) {
        if (task != null && task.getProject() != null && task.getProject().getId() != null) {
            if (projectFileLeaseService == null) {
                throw new IllegalStateException(
                        "ProjectFileLeaseService is required for file lease cleanup on project-associated task '" + task.getTaskId() + "'"
                );
            }
            projectFileLeaseService.releaseHeldTaskLeases(task.getProject().getId(), task.getTaskId());
        }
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
        return startTask(user, goal, projectId, null, false);
    }

    @Transactional
    public Map<String, Object> startTask(
            User user,
            String goal,
            Long projectId,
            Long conversationId,
            boolean linkConversation
    ) {
        return startTask(user, goal, projectId, conversationId, linkConversation, null, null, null, null);
    }

    public Map<String, Object> startTask(
            User user,
            String goal,
            Long projectId,
            Long conversationId,
            boolean linkConversation,
            String taskType,
            String parentTaskId,
            List<String> dependsOnTaskIds,
            String executionStageJson
    ) {
        return startTask(user, goal, projectId, conversationId, linkConversation, taskType, parentTaskId, dependsOnTaskIds, executionStageJson, null);
    }

    @Transactional
    public Map<String, Object> startTask(
            User user,
            String goal,
            Long projectId,
            Long conversationId,
            boolean linkConversation,
            String taskType,
            String parentTaskId,
            List<String> dependsOnTaskIds,
            String executionStageJson,
            com.aiforge.backend.dto.EngineeringPolicyRequest engineeringPolicy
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

        String cleanTaskType = taskType == null || taskType.isBlank() ? null : truncate(taskType.trim(), 64);
        String cleanParentTaskId = parentTaskId == null || parentTaskId.isBlank() ? null : parentTaskId.trim();
        if (cleanParentTaskId != null) {
            Optional<AgentTask> parentOpt = taskRepository.findByTaskIdAndUser_Id(cleanParentTaskId, user.getId());
            if (parentOpt.isEmpty()) {
                return response(false, "parent_task_not_found", "Parent task not found or not owned by user.");
            }
            if (project != null) {
                Long parentProjId = parentOpt.get().getProject() != null ? parentOpt.get().getProject().getId() : null;
                if (!Objects.equals(parentProjId, project.getId())) {
                    return response(false, "cross_project_dependency", "Parent task belongs to a different project scope.");
                }
            }
        }

        List<String> normalizedDeps = normalizeDependencyIds(dependsOnTaskIds);
        for (String depId : normalizedDeps) {
            Optional<AgentTask> depOpt = taskRepository.findByTaskIdAndUser_Id(depId, user.getId());
            if (depOpt.isEmpty()) {
                return response(false, "dependency_task_not_found", "Dependency task not found or not owned by user: " + depId);
            }
            if (project != null) {
                Long depProjId = depOpt.get().getProject() != null ? depOpt.get().getProject().getId() : null;
                if (!Objects.equals(depProjId, project.getId())) {
                    return response(false, "cross_project_dependency", "Dependency task belongs to a different project scope: " + depId);
                }
            }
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
        task.setTaskType(cleanTaskType);
        task.setParentTaskId(cleanParentTaskId);
        if (!normalizedDeps.isEmpty()) {
            try {
                task.setDependsOnJson(JSON_MAPPER.writeValueAsString(normalizedDeps));
            } catch (Exception ignored) {
                // Non-fatal
            }
        }
        if (executionStageJson != null && !executionStageJson.isBlank()) {
            task.setExecutionStageJson(truncate(executionStageJson.trim(), MAX_EXECUTION_STATE_SIZE));
        }

        Long resolvedConversationId = null;
        if (conversationRepository != null
                && messageRepository != null
                && (conversationId != null || linkConversation)) {
            Conversation conversation = null;
            if (conversationId != null) {
                Optional<Conversation> convOpt = conversationRepository.findByIdAndUserEmail(
                        conversationId,
                        user.getEmail()
                );
                if (convOpt.isEmpty()) {
                    return response(
                            false,
                            "conversation_not_found",
                            "Conversation not found or not owned by user: " + conversationId
                    );
                }
                conversation = convOpt.get();
            } else {
                String title = goal.length() > 60 ? goal.substring(0, 60) + "..." : goal;
                conversation = new Conversation(
                        null,
                        title,
                        user.getEmail(),
                        LocalDateTime.now()
                );
                conversation.setPinned(false);
                if (project != null) {
                    conversation.setSelectedProjectId(project.getId());
                }
                conversation = conversationRepository.save(conversation);
            }

            resolvedConversationId = conversation.getId();
            messageRepository.save(new Message(
                    null,
                    conversation,
                    "USER",
                    goal,
                    LocalDateTime.now()
            ));

            try {
                ObjectNode initialCheckpoint = JSON_MAPPER.createObjectNode();
                initialCheckpoint.put("conversation_id", resolvedConversationId);
                task.setCheckpointJson(JSON_MAPPER.writeValueAsString(initialCheckpoint));
            } catch (Exception ignored) {
                // Non-fatal: task creation still proceeds.
            }
        }

        taskRepository.save(task);

        if (EngineeringPolicyService.isEngineeringTaskType(cleanTaskType)) {
            if (engineeringPolicyService == null) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "EngineeringPolicyService unavailable"
                );
            }
            engineeringPolicyService.createAndAuthorizePolicy(user, task, project, engineeringPolicy);
        }

        Map<String, Object> started = taskResponse("queued", task);
        if (resolvedConversationId != null) {
            started.put("conversation_id", resolvedConversationId);
        }
        return started;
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

        AgentTask task = findOwnedTask(user, normalizedTaskId);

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

        AgentTask task = lockOwnedTask(user, normalizedTaskId);

        if (task == null) {
            return response(false, "task_not_found", "Task was not found.");
        }

        if (("queued".equals(task.getStatus()) || "running".equals(task.getStatus()))
                && isCaptchaUserConfirmedCheckpoint(task)) {
            Map<String, Object> alreadyResumed = taskResponse(task.getStatus(), task);
            alreadyResumed.put("duplicate_prevented", true);
            return alreadyResumed;
        }

        if (!"waiting_user".equals(task.getStatus())) {
            return response(
                    false,
                    "invalid_captcha_resume_state",
                    "Only a task waiting for user confirmation can be resumed here."
            );
        }

        if (hasActiveWorkerLease(task, getCurrentTime())) {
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

        recordHumanInterventionAction(
                task,
                checkpoint.path("current_url").asText(null)
        );

        return taskResponse("queued", task);
    }

    private void recordHumanInterventionAction(AgentTask task, String currentUrl) {
        if (actionRepository == null || task == null) {
            return;
        }
        try {
            AgentTaskAction action = new AgentTaskAction();
            action.setTask(task);
            action.setAttempt(1);
            action.setStep(Math.max(1, task.getCurrentStep()));
            action.setTool("human_intervention");
            action.setAction("captcha_user_confirmed");
            action.setTarget(currentUrl != null && !currentUrl.isBlank() ? currentUrl : null);
            action.setExecutionState("succeeded");
            action.setCompleted(true);
            action.setSuccessful(true);
            action.setResultStatus("captcha_user_confirmed");
            action.setCreatedAt(Instant.now());
            actionRepository.save(action);
        } catch (Exception ignored) {
            // Non-fatal audit trail failure must not block task resume.
        }
    }

    private boolean isCaptchaUserConfirmedCheckpoint(AgentTask task) {
        if (task == null || task.getCheckpointJson() == null || task.getCheckpointJson().isBlank()) {
            return false;
        }
        try {
            JsonNode checkpoint = JSON_MAPPER.readTree(task.getCheckpointJson());
            return checkpoint != null
                    && checkpoint.isObject()
                    && "captcha_user_confirmed".equals(checkpoint.path("last_action").asText());
        } catch (Exception ignored) {
            return false;
        }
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

    /**
     * Step 49G-R13.5: Narrowly scoped recovery transition for an eligible failed
     * engineering task to retry read-only proposal generation only.
     * Never approves or applies file changes.
     */
    @Transactional
    public Map<String, Object> retryEngineeringProposalFromFailure(
            User user,
            String taskId,
            String reason,
            String idempotencyKey,
            String expectedPolicyHash
    ) {
        if (user == null || user.getId() == null) {
            return retryError(401, "invalid_user", "Authenticated user is required.");
        }
        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return retryError(400, "invalid_task_id", "Task ID is required.");
        }

        trySetLockTimeout();

        AgentTask task = taskRepository.findByTaskIdForUpdate(normalizedTaskId).orElse(null);
        if (task == null) {
            return retryError(404, "task_not_found", "Task was not found.");
        }
        if (task.getUser() == null || !Objects.equals(task.getUser().getId(), user.getId())) {
            return retryError(403, "forbidden_task_owner", "Only the authenticated task owner may retry proposal generation.");
        }

        String normalizedKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? null
                : truncate(idempotencyKey.trim(), 128);
        if (normalizedKey != null) {
            AgentTaskAction existing = actionRepository
                    .findByTask_TaskIdAndIdempotencyKey(normalizedTaskId, normalizedKey)
                    .orElse(null);
            if (existing != null) {
                if ("retry_proposal".equals(existing.getTool())
                        && "retry_engineering_proposal".equals(existing.getAction())) {
                    Map<String, Object> replay = taskResponse("idempotent_replay", task);
                    replay.put("idempotent_replay", true);
                    replay.put("idempotency_key", normalizedKey);
                    replay.put("http_status", 200);
                    return replay;
                }
                return retryError(409, "idempotency_conflict", "Idempotency key already bound to a different action.");
            }
        }

        if (!"failed".equals(task.getStatus())) {
            return retryError(409, "invalid_retry_state", "Only failed tasks are eligible for engineering proposal retry.");
        }
        if (!EngineeringPolicyService.isEngineeringTaskType(task.getTaskType())) {
            return retryError(409, "not_engineering_task", "Only engineering tasks are eligible for proposal retry.");
        }
        if (engineeringPolicyService == null) {
            return retryError(503, "engineering_policy_service_unavailable", "EngineeringPolicyService is unavailable.");
        }

        com.aiforge.backend.entity.EngineeringTaskPolicy policy = engineeringPolicyService
                .findPolicyByTaskId(normalizedTaskId)
                .orElse(null);
        if (policy == null) {
            return retryError(409, "engineering_policy_missing", "An immutable EngineeringTaskPolicy is required to retry.");
        }

        Project project = task.getProject();
        if (project == null || project.getId() == null) {
            return retryError(409, "project_required", "A bound project workspace is required to retry.");
        }
        if (policy.getProject() == null || !Objects.equals(policy.getProject().getId(), project.getId())) {
            return retryError(409, "policy_project_mismatch", "Task project does not match EngineeringTaskPolicy project.");
        }
        if (project.getUserEmail() == null || user.getEmail() == null
                || !project.getUserEmail().equalsIgnoreCase(user.getEmail())) {
            return retryError(403, "invalid_project_ownership", "Project ownership validation failed.");
        }
        if (policy.getPolicyHash() == null || policy.getPolicyHash().isBlank()) {
            return retryError(409, "engineering_policy_hash_missing", "EngineeringTaskPolicy hash is missing.");
        }
        if (expectedPolicyHash != null && !expectedPolicyHash.isBlank()
                && !policy.getPolicyHash().equalsIgnoreCase(expectedPolicyHash.trim())) {
            return retryError(409, "policy_hash_mismatch", "Expected policy hash does not match stored immutable policy.");
        }

        Instant now = getCurrentTime();
        if ((task.getWorkerId() != null && !task.getWorkerId().isBlank())
                || (task.getLeaseExpiresAt() != null && task.getLeaseExpiresAt().isAfter(now))) {
            return retryError(409, "active_worker_lease", "Task cannot be retried while a worker lease is present.");
        }

        if (approvalRequestRepository != null) {
            List<com.aiforge.backend.entity.ApprovalRequest> approvals = approvalRequestRepository
                    .findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(normalizedTaskId, user.getId());
            for (com.aiforge.backend.entity.ApprovalRequest ar : approvals) {
                com.aiforge.backend.entity.ApprovalState state = ar.getStatus();
                if (state == com.aiforge.backend.entity.ApprovalState.PENDING
                        || state == com.aiforge.backend.entity.ApprovalState.APPROVED
                        || state == com.aiforge.backend.entity.ApprovalState.EXECUTING
                        || state == com.aiforge.backend.entity.ApprovalState.EXECUTED
                        || state == com.aiforge.backend.entity.ApprovalState.OUTCOME_UNKNOWN) {
                    return retryError(409, "approval_state_blocks_retry",
                            "Task has an existing approval state (" + state.name() + ") that blocks proposal retry.");
                }
            }
        }

        List<AgentTaskAction> actions = actionRepository
                .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(normalizedTaskId, user.getId());
        for (AgentTaskAction a : actions) {
            boolean isGuardedBatch = "apply_guarded_batch".equals(a.getTool())
                    || "batch_edit".equals(a.getAction());
            if (isGuardedBatch && (a.isSuccessful() || "succeeded".equals(a.getExecutionState()))) {
                return retryError(409, "guarded_batch_already_applied",
                        "Task has already applied a guarded batch write and cannot be retried.");
            }
            if ("started".equals(a.getExecutionState())
                    || "outcome_unknown".equals(a.getExecutionState())) {
                return retryError(409, "unresolved_action_state",
                        "Task has an unresolved action execution state (" + a.getExecutionState() + ").");
            }
        }

        if (projectFileLeaseService.hasConflictingFileLease(project.getId(), normalizedTaskId, now)) {
            return retryError(409, "conflicting_file_lease",
                    "Conflicting active project file lease blocks proposal retry.");
        }

        String cleanReason = (reason == null || reason.isBlank())
                ? "manual_proposal_retry"
                : truncate(reason.trim(), 500);
        String updatedCheckpoint = prepareCheckpointForProposalRetry(
                task.getCheckpointJson(), cleanReason, user.getId(), now
        );

        task.setStatus("queued");
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setFinishedAt(null);
        task.setCheckpointJson(updatedCheckpoint);
        task.setUpdatedAt(now);
        taskRepository.save(task);

        int nextAttempt = actions.stream().mapToInt(AgentTaskAction::getAttempt).max().orElse(0) + 1;
        AgentTaskAction retryAction = new AgentTaskAction();
        retryAction.setTask(task);
        retryAction.setAttempt(nextAttempt);
        retryAction.setStep(task.getCurrentStep());
        retryAction.setCompleted(true);
        retryAction.setTool("retry_proposal");
        retryAction.setAction("retry_engineering_proposal");
        retryAction.setSuccessful(true);
        retryAction.setResultStatus("queued");
        retryAction.setExecutionState("succeeded");
        retryAction.setIdempotencyKey(normalizedKey);
        retryAction.setTarget(truncate(
                "policy=" + policy.getPolicyId() + ";actor=" + user.getId() + ";reason=" + cleanReason,
                255
        ));
        retryAction.setCreatedAt(now);
        actionRepository.save(retryAction);

        Map<String, Object> result = taskResponse("queued", task);
        result.put("idempotent_replay", false);
        result.put("policy_id", policy.getPolicyId());
        result.put("policy_hash", policy.getPolicyHash());
        if (normalizedKey != null) {
            result.put("idempotency_key", normalizedKey);
        }
        result.put("http_status", 200);
        return result;
    }

    private Map<String, Object> retryError(int httpStatus, String status, String message) {
        Map<String, Object> err = response(false, status, message);
        err.put("http_status", httpStatus);
        return err;
    }

    private String prepareCheckpointForProposalRetry(
            String rawCheckpointJson,
            String reason,
            Long actorUserId,
            Instant now
    ) {
        ObjectNode root;
        try {
            if (rawCheckpointJson != null && !rawCheckpointJson.isBlank()) {
                JsonNode parsed = JSON_MAPPER.readTree(rawCheckpointJson);
                root = parsed != null && parsed.isObject() ? (ObjectNode) parsed : JSON_MAPPER.createObjectNode();
            } else {
                root = JSON_MAPPER.createObjectNode();
            }
        } catch (Exception ignored) {
            root = JSON_MAPPER.createObjectNode();
        }

        for (String key : List.of(
                "proposal", "proposal_fp", "proposal_id", "approval_id", "approval_granted",
                "browser_tab_id", "tab_id", "tabId", "error", "failure_reason"
        )) {
            root.remove(key);
        }
        root.put("last_action", "engineering_proposal_retry_queued");
        root.put("verification", "proposal_retry_queued");
        root.put("retry_reason", reason);
        root.put("retry_requested_at", now.toString());
        root.put("retry_actor_user_id", actorUserId);

        JsonNode engNode = root.get("engineering_delegation");
        if (engNode != null && engNode.isObject()) {
            ObjectNode eng = (ObjectNode) engNode;
            for (String key : List.of("assigned_worker", "browser_tab_id", "tab_id", "tabId")) {
                eng.remove(key);
            }
            eng.put("status", "queued");
            eng.put("completion_state", "queued");

            JsonNode stepNode = eng.get("step49d");
            if (stepNode != null && stepNode.isObject()) {
                ObjectNode step = (ObjectNode) stepNode;
                for (String key : List.of(
                        "proposal_fp", "proposal_id", "approval_id", "approval_granted",
                        "browser_tab_id", "tab_id", "tabId", "stale_proposal"
                )) {
                    step.remove(key);
                }
                step.put("stage", "PROPOSAL_GENERATION");
                step.put("status", "queued");
                step.put("requires_freshness_revalidation", true);
            }
        }

        try {
            String serialized = JSON_MAPPER.writeValueAsString(root);
            return truncate(serialized, MAX_EXECUTION_STATE_SIZE);
        } catch (Exception ex) {
            return rawCheckpointJson;
        }
    }

    /**
     * Step 49G-R13.7: Narrowly scoped reconciliation for WAITING_USER tasks whose
     * ChatGPT submission outcome is uncertain (SUBMISSION_UNVERIFIED).
     */
    @Transactional
    public Map<String, Object> reconcileSubmissionOutcome(
            User user,
            String taskId,
            String promptHash,
            String outcome,
            boolean reviewedConfirmation,
            String browserEvidence,
            String reviewNote,
            String idempotencyKey
    ) {
        if (user == null || user.getId() == null) {
            return retryError(401, "invalid_user", "Authenticated user is required.");
        }
        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return retryError(400, "invalid_task_id", "Task ID is required.");
        }
        String normalizedOutcome = outcome == null ? "" : outcome.trim().toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("CONFIRMED_SUBMITTED", "CONFIRMED_NOT_SUBMITTED", "STILL_UNCERTAIN").contains(normalizedOutcome)) {
            return retryError(400, "invalid_reconcile_outcome", "Outcome must be CONFIRMED_SUBMITTED, CONFIRMED_NOT_SUBMITTED, or STILL_UNCERTAIN.");
        }
        String normalizedPromptHash = promptHash == null ? "" : promptHash.trim().toLowerCase(java.util.Locale.ROOT);
        if (!normalizedPromptHash.matches("^[a-f0-9]{64}$")) {
            return retryError(400, "invalid_prompt_hash", "A 64-hex SHA-256 promptHash is required.");
        }

        trySetLockTimeout();

        AgentTask task = taskRepository.findByTaskIdForUpdate(normalizedTaskId).orElse(null);
        if (task == null) {
            return retryError(404, "task_not_found", "Task was not found.");
        }
        if (task.getUser() == null || !Objects.equals(task.getUser().getId(), user.getId())) {
            return retryError(403, "forbidden_task_owner", "Only the authenticated task owner may reconcile submission outcome.");
        }

        String normalizedKey = (idempotencyKey == null || idempotencyKey.isBlank())
                ? null
                : truncate(idempotencyKey.trim(), 128);
        if (normalizedKey != null) {
            AgentTaskAction existing = actionRepository
                    .findByTask_TaskIdAndIdempotencyKey(normalizedTaskId, normalizedKey)
                    .orElse(null);
            if (existing != null) {
                if ("reconcile_submission".equals(existing.getTool())
                        && "reconcile_chatgpt_submission".equals(existing.getAction())) {
                    Map<String, Object> replay = taskResponse("idempotent_replay", task);
                    replay.put("idempotent_replay", true);
                    replay.put("idempotency_key", normalizedKey);
                    replay.put("outcome", existing.getResultStatus());
                    replay.put("http_status", 200);
                    return replay;
                }
                return retryError(409, "idempotency_conflict", "Idempotency key already bound to a different action.");
            }
        }

        if (!"waiting_user".equals(task.getStatus())) {
            return retryError(409, "invalid_reconcile_state", "Submission reconciliation requires task status waiting_user.");
        }
        if (!EngineeringPolicyService.isEngineeringTaskType(task.getTaskType())) {
            return retryError(409, "not_engineering_task", "Only engineering tasks support submission reconciliation.");
        }
        if (engineeringPolicyService == null
                || engineeringPolicyService.findPolicyByTaskId(normalizedTaskId).isEmpty()) {
            return retryError(409, "engineering_policy_missing", "An immutable EngineeringTaskPolicy is required.");
        }
        Project project = task.getProject();
        if (project == null || project.getUserEmail() == null || user.getEmail() == null
                || !project.getUserEmail().equalsIgnoreCase(user.getEmail())) {
            return retryError(403, "invalid_project_ownership", "Project ownership validation failed.");
        }

        Instant now = getCurrentTime();
        if ((task.getWorkerId() != null && !task.getWorkerId().isBlank())
                || (task.getLeaseExpiresAt() != null && task.getLeaseExpiresAt().isAfter(now))) {
            return retryError(409, "active_worker_lease", "Cannot reconcile while a worker lease is active.");
        }
        if (approvalRequestRepository != null) {
            for (com.aiforge.backend.entity.ApprovalRequest ar :
                    approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(normalizedTaskId, user.getId())) {
                com.aiforge.backend.entity.ApprovalState st = ar.getStatus();
                if (st == com.aiforge.backend.entity.ApprovalState.PENDING
                        || st == com.aiforge.backend.entity.ApprovalState.APPROVED
                        || st == com.aiforge.backend.entity.ApprovalState.EXECUTING
                        || st == com.aiforge.backend.entity.ApprovalState.EXECUTED
                        || st == com.aiforge.backend.entity.ApprovalState.OUTCOME_UNKNOWN) {
                    return retryError(409, "approval_state_blocks_reconcile", "Approval state blocks reconciliation.");
                }
            }
        }

        List<AgentTaskAction> actions = actionRepository
                .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(normalizedTaskId, user.getId());
        for (AgentTaskAction a : actions) {
            boolean isGuardedBatch = "apply_guarded_batch".equals(a.getTool())
                    || "batch_edit".equals(a.getAction());
            if (isGuardedBatch && (a.isSuccessful() || "succeeded".equals(a.getExecutionState()))) {
                return retryError(409, "guarded_batch_already_applied", "Task has already applied a guarded batch write.");
            }
            if ("started".equals(a.getExecutionState())
                    || "outcome_unknown".equals(a.getExecutionState())) {
                return retryError(409, "unresolved_action_state", "Task has an unresolved action execution state.");
            }
        }

        String cleanEvidence = browserEvidence == null ? "" : truncate(browserEvidence.trim(), 300);
        String cleanNote = reviewNote == null ? "" : truncate(reviewNote.trim(), 300);
        if ("CONFIRMED_SUBMITTED".equals(normalizedOutcome)
                && cleanEvidence.isEmpty()
                && !(reviewedConfirmation && !cleanNote.isEmpty())) {
            return retryError(409, "reconciliation_evidence_required",
                    "Confirming submission requires supporting browserEvidence or an explicit reviewed confirmation note.");
        }

        ObjectNode root;
        try {
            JsonNode parsed = task.getCheckpointJson() != null && !task.getCheckpointJson().isBlank()
                    ? JSON_MAPPER.readTree(task.getCheckpointJson())
                    : JSON_MAPPER.createObjectNode();
            root = parsed != null && parsed.isObject() ? (ObjectNode) parsed : JSON_MAPPER.createObjectNode();
        } catch (Exception ex) {
            return retryError(409, "invalid_checkpoint_json", "Task checkpoint could not be parsed.");
        }

        JsonNode submittedNode = root.get("submitted_prompts");
        if (submittedNode == null || !submittedNode.isObject()
                || !submittedNode.has(normalizedPromptHash)
                || !submittedNode.get(normalizedPromptHash).isObject()) {
            return retryError(409, "submission_prompt_not_found",
                    "Prompt hash was not found in task submitted_prompts checkpoint.");
        }

        ObjectNode promptRec = (ObjectNode) submittedNode.get(normalizedPromptHash);
        ObjectNode recMap = root.has("submission_reconciliation") && root.get("submission_reconciliation").isObject()
                ? (ObjectNode) root.get("submission_reconciliation")
                : root.putObject("submission_reconciliation");
        ObjectNode recEntry = recMap.putObject(normalizedPromptHash);
        recEntry.put("outcome", normalizedOutcome);
        recEntry.put("prompt_hash", normalizedPromptHash);
        recEntry.put("reviewed_confirmation", reviewedConfirmation);
        recEntry.put("reviewed_by_user_id", user.getId());
        recEntry.put("reviewed_at", now.toString());
        if (!cleanEvidence.isEmpty()) {
            recEntry.put("browser_evidence", cleanEvidence);
        }
        if (!cleanNote.isEmpty()) {
            recEntry.put("review_note", cleanNote);
        }
        recEntry.put("consumed", false);

        if ("CONFIRMED_SUBMITTED".equals(normalizedOutcome)) {
            promptRec.put("state", "SUBMITTED_CONFIRMED");
            promptRec.put("status", "submitted");
            root.put("last_action", "submission_reconciled_confirmed");
            task.setStatus("queued");
            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
            task.setFinishedAt(null);
        } else if ("CONFIRMED_NOT_SUBMITTED".equals(normalizedOutcome)) {
            promptRec.put("state", "PREPARED");
            promptRec.put("status", "prepared");
            root.put("last_action", "submission_reconciled_not_submitted");
            task.setStatus("queued");
            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
            task.setFinishedAt(null);
        } else {
            promptRec.put("state", "SUBMISSION_UNVERIFIED");
            promptRec.put("status", "submission_unverified");
            root.put("last_action", "submission_reconciled_uncertain");
            task.setStatus("waiting_user");
        }

        try {
            task.setCheckpointJson(truncate(JSON_MAPPER.writeValueAsString(root), MAX_EXECUTION_STATE_SIZE));
        } catch (Exception ex) {
            return retryError(500, "checkpoint_serialization_failed", "Failed to serialize reconciled checkpoint.");
        }
        task.setUpdatedAt(now);
        taskRepository.save(task);

        int nextAttempt = actions.stream().mapToInt(AgentTaskAction::getAttempt).max().orElse(0) + 1;
        AgentTaskAction action = new AgentTaskAction();
        action.setTask(task);
        action.setAttempt(nextAttempt);
        action.setStep(task.getCurrentStep());
        action.setCompleted(true);
        action.setTool("reconcile_submission");
        action.setAction("reconcile_chatgpt_submission");
        action.setSuccessful(true);
        action.setResultStatus(normalizedOutcome);
        action.setExecutionState("succeeded");
        action.setIdempotencyKey(normalizedKey);
        action.setTarget(truncate("prompt=" + normalizedPromptHash.substring(0, 16) + ";outcome=" + normalizedOutcome, 255));
        action.setCreatedAt(now);
        actionRepository.save(action);

        Map<String, Object> result = taskResponse(task.getStatus(), task);
        result.put("idempotent_replay", false);
        result.put("outcome", normalizedOutcome);
        result.put("prompt_hash", normalizedPromptHash);
        if (normalizedKey != null) {
            result.put("idempotency_key", normalizedKey);
        }
        result.put("http_status", 200);
        return result;
    }

    /**
     * Step 49G-R13.8.1: Narrowly scoped legacy recovery for a failed engineering task
     * using a user-reviewed, manually supplied ChatGPT proposal response.
     * Parses strictly, validates against immutable policy & fresh disk hashes, creates
     * one PENDING ApprovalRequest via ApprovalGateService, and never approves or writes files.
     */
    @Transactional
    public Map<String, Object> recoverLegacyEngineeringProposalResponse(
            User user,
            String taskId,
            String rawProposalJson,
            boolean reviewedConfirmation,
            String reviewNote,
            String idempotencyKey,
            String expectedPolicyHash,
            Map<String, String> expectedFileHashes
    ) {
        if (user == null || user.getId() == null) {
            return retryError(401, "invalid_user", "Authenticated user is required.");
        }
        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return retryError(400, "invalid_task_id", "Task ID is required.");
        }
        String cleanNote = reviewNote == null ? "" : truncate(reviewNote.trim(), 300);
        if (!reviewedConfirmation || cleanNote.isEmpty()) {
            return retryError(400, "review_confirmation_required",
                    "Authenticated review confirmation and non-empty reviewNote are required.");
        }
        String normalizedKey = idempotencyKey == null ? "" : truncate(idempotencyKey.trim(), 128);
        if (normalizedKey.isEmpty()) {
            return retryError(400, "idempotency_key_required", "A durable idempotencyKey is required.");
        }

        trySetLockTimeout();

        AgentTask task = taskRepository.findByTaskIdForUpdate(normalizedTaskId).orElse(null);
        if (task == null) {
            return retryError(404, "task_not_found", "Task was not found.");
        }
        if (task.getUser() == null || !Objects.equals(task.getUser().getId(), user.getId())) {
            return retryError(403, "forbidden_task_owner", "Only the authenticated task owner may recover a legacy response.");
        }

        AgentTaskAction existingAction = actionRepository
                .findByTask_TaskIdAndIdempotencyKey(normalizedTaskId, normalizedKey)
                .orElse(null);
        if (existingAction != null) {
            if ("recover_legacy_response".equals(existingAction.getTool())
                    && "recover_legacy_chatgpt_proposal".equals(existingAction.getAction())) {
                Map<String, Object> replay = taskResponse(task.getStatus(), task);
                replay.put("idempotent_replay", true);
                replay.put("idempotency_key", normalizedKey);
                if (approvalRequestRepository != null) {
                    approvalRequestRepository.findByTask_TaskIdAndStatusOrderByCreatedAtAsc(
                            normalizedTaskId, com.aiforge.backend.entity.ApprovalState.PENDING
                    ).stream().findFirst().ifPresent(ar -> replay.put("approval_id", ar.getApprovalId()));
                }
                replay.put("http_status", 200);
                return replay;
            }
            return retryError(409, "idempotency_conflict", "Idempotency key already bound to a different action.");
        }

        if (!"failed".equals(task.getStatus())) {
            return retryError(409, "invalid_recovery_state", "Legacy response recovery requires task status failed.");
        }
        if (!EngineeringPolicyService.isEngineeringTaskType(task.getTaskType())) {
            return retryError(409, "not_engineering_task", "Only engineering tasks support legacy proposal recovery.");
        }
        if (engineeringPolicyService == null || approvalGateService == null) {
            return retryError(503, "services_unavailable", "EngineeringPolicyService and ApprovalGateService are required.");
        }

        com.aiforge.backend.entity.EngineeringTaskPolicy policy = engineeringPolicyService
                .findPolicyByTaskId(normalizedTaskId)
                .orElse(null);
        if (policy == null) {
            return retryError(409, "engineering_policy_missing", "An immutable EngineeringTaskPolicy is required.");
        }

        Project project = task.getProject();
        if (project == null || project.getId() == null || project.getProjectPath() == null || project.getProjectPath().isBlank()) {
            return retryError(409, "project_required", "A bound project workspace is required.");
        }
        if (policy.getProject() == null || !Objects.equals(policy.getProject().getId(), project.getId())) {
            return retryError(409, "policy_project_mismatch", "Task project does not match EngineeringTaskPolicy project.");
        }
        if (project.getUserEmail() == null || user.getEmail() == null
                || !project.getUserEmail().equalsIgnoreCase(user.getEmail())) {
            return retryError(403, "invalid_project_ownership", "Project ownership validation failed.");
        }
        if (policy.getPolicyHash() == null || policy.getPolicyHash().isBlank()) {
            return retryError(409, "engineering_policy_hash_missing", "EngineeringTaskPolicy hash is missing.");
        }
        if (expectedPolicyHash != null && !expectedPolicyHash.isBlank()
                && !policy.getPolicyHash().equalsIgnoreCase(expectedPolicyHash.trim())) {
            return retryError(409, "policy_hash_mismatch", "Expected policy hash does not match stored immutable policy.");
        }

        Instant now = getCurrentTime();
        if ((task.getWorkerId() != null && !task.getWorkerId().isBlank())
                || (task.getLeaseExpiresAt() != null && task.getLeaseExpiresAt().isAfter(now))) {
            return retryError(409, "active_worker_lease", "Cannot recover while a worker lease is active.");
        }
        if (approvalRequestRepository != null) {
            for (com.aiforge.backend.entity.ApprovalRequest ar :
                    approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(normalizedTaskId, user.getId())) {
                com.aiforge.backend.entity.ApprovalState st = ar.getStatus();
                if (st == com.aiforge.backend.entity.ApprovalState.PENDING
                        || st == com.aiforge.backend.entity.ApprovalState.APPROVED
                        || st == com.aiforge.backend.entity.ApprovalState.EXECUTING
                        || st == com.aiforge.backend.entity.ApprovalState.EXECUTED
                        || st == com.aiforge.backend.entity.ApprovalState.OUTCOME_UNKNOWN) {
                    return retryError(409, "approval_state_blocks_recovery",
                            "Existing approval state (" + st.name() + ") blocks legacy recovery.");
                }
            }
        }

        List<AgentTaskAction> actions = actionRepository
                .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(normalizedTaskId, user.getId());
        for (AgentTaskAction a : actions) {
            boolean isGuardedBatch = "apply_guarded_batch".equals(a.getTool())
                    || "batch_edit".equals(a.getAction());
            if (isGuardedBatch && (a.isSuccessful() || "succeeded".equals(a.getExecutionState()))) {
                return retryError(409, "guarded_batch_already_applied", "Task has already applied a guarded batch write.");
            }
            if ("started".equals(a.getExecutionState()) || "outcome_unknown".equals(a.getExecutionState())) {
                return retryError(409, "unresolved_action_state", "Task has an unresolved action execution state.");
            }
        }
        if (projectFileLeaseService.hasConflictingFileLease(project.getId(), normalizedTaskId, now)) {
            return retryError(409, "conflicting_file_lease", "Conflicting active project file lease blocks recovery.");
        }

        // Strict JSON proposal parsing (reject malformed or ambiguous content)
        if (rawProposalJson == null || rawProposalJson.isBlank()) {
            return retryError(400, "malformed_proposal_json", "Proposal JSON is required.");
        }
        JsonNode proposalNode;
        try {
            proposalNode = JSON_MAPPER.readTree(rawProposalJson.trim());
        } catch (Exception ex) {
            return retryError(400, "malformed_proposal_json", "Proposal response is not valid JSON.");
        }
        if (proposalNode == null || !proposalNode.isObject() || !proposalNode.has("edits") || !proposalNode.get("edits").isArray()) {
            return retryError(400, "malformed_proposal_json", "Proposal JSON must be an object with an 'edits' array.");
        }
        String rationale = proposalNode.has("rationale") && proposalNode.get("rationale").isTextual()
                ? proposalNode.get("rationale").asText().trim()
                : "";
        if (rationale.isEmpty()) {
            return retryError(400, "malformed_proposal_json", "Proposal JSON must include a non-empty 'rationale' string.");
        }
        JsonNode editsNode = proposalNode.get("edits");
        if (editsNode.isEmpty() || editsNode.size() > 10) {
            return retryError(400, "malformed_proposal_json", "Proposal 'edits' must contain 1 to 10 entries.");
        }

        List<String> allowedPaths;
        List<String> protectedPaths;
        java.nio.file.Path workspaceRealRoot;
        try {
            allowedPaths = JSON_MAPPER.readValue(
                    policy.getAllowedPathsJson(),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}
            );
            protectedPaths = JSON_MAPPER.readValue(
                    policy.getProtectedPathsJson(),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}
            );
            workspaceRealRoot = java.nio.file.Path.of(project.getProjectPath()).toRealPath();
        } catch (Exception ex) {
            return retryError(409, "workspace_or_policy_unreadable", "Unable to resolve project workspace or policy paths.");
        }

        Set<String> allowedSet = new java.util.HashSet<>();
        for (String p : allowedPaths) {
            allowedSet.add(p.replace("\\", "/").trim());
        }
        Set<String> protectedSet = new java.util.HashSet<>();
        for (String p : protectedPaths) {
            protectedSet.add(p.replace("\\", "/").trim());
        }

        List<Map<String, Object>> boundEdits = new ArrayList<>();
        List<Map<String, Object>> canonicalForFp = new ArrayList<>();
        Map<String, String> trustedFileHashes = new LinkedHashMap<>();
        StringBuilder diffPreview = new StringBuilder();

        for (JsonNode editNode : editsNode) {
            if (editNode == null || !editNode.isObject()
                    || !editNode.has("relativeFilePath") || !editNode.get("relativeFilePath").isTextual()
                    || !editNode.has("newContent") || !editNode.get("newContent").isTextual()) {
                return retryError(400, "malformed_proposal_json", "Each edit must contain string 'relativeFilePath' and 'newContent'.");
            }
            String rawRel = editNode.get("relativeFilePath").asText().trim().replace("\\", "/");
            if (rawRel.isEmpty() || rawRel.startsWith("/") || rawRel.contains("..") || rawRel.contains(":")) {
                return retryError(409, "policy_violation", "Invalid relativeFilePath: " + rawRel);
            }
            if (protectedSet.contains(rawRel)) {
                return retryError(409, "policy_violation", "Protected file cannot be modified: " + rawRel);
            }
            if (!allowedSet.contains(rawRel)) {
                return retryError(409, "policy_violation", "File outside allowedPaths: " + rawRel);
            }

            java.nio.file.Path resolved = workspaceRealRoot.resolve(rawRel).normalize();
            if (!resolved.startsWith(workspaceRealRoot) || !java.nio.file.Files.isRegularFile(resolved)) {
                return retryError(409, "source_file_missing", "Target file does not exist in workspace: " + rawRel);
            }
            String currentContent;
            String freshHash;
            try {
                byte[] bytes = java.nio.file.Files.readAllBytes(resolved);
                freshHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(bytes);
                currentContent = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception ex) {
                return retryError(409, "source_file_unreadable", "Could not read current source file: " + rawRel);
            }

            if (expectedFileHashes != null && expectedFileHashes.containsKey(rawRel)) {
                String expected = String.valueOf(expectedFileHashes.get(rawRel)).trim();
                if (!freshHash.equalsIgnoreCase(expected)) {
                    return retryError(409, "source_hash_mismatch", "Source file hash changed on disk for " + rawRel);
                }
            }

            String newContent = editNode.get("newContent").asText();
            String editReason = editNode.has("reason") && editNode.get("reason").isTextual()
                    ? editNode.get("reason").asText().trim()
                    : "User-reviewed manual ChatGPT proposal recovery";

            trustedFileHashes.put(rawRel, freshHash);

            Map<String, Object> bound = new LinkedHashMap<>();
            bound.put("relativeFilePath", rawRel);
            bound.put("newContent", newContent);
            bound.put("expectedCurrentHash", freshHash);
            bound.put("reason", editReason);
            boundEdits.add(bound);

            Map<String, Object> canon = new java.util.TreeMap<>();
            canon.put("expectedCurrentHash", freshHash);
            canon.put("newContent", newContent);
            canon.put("relativeFilePath", rawRel);
            canonicalForFp.add(canon);

            diffPreview.append("--- a/").append(rawRel).append("\n")
                    .append("+++ b/").append(rawRel).append("\n")
                    .append("-").append(currentContent.replace("\n", "\n-")).append("\n")
                    .append("+").append(newContent.replace("\n", "\n+")).append("\n");
        }

        String proposalFp;
        try {
            ObjectMapper sortedMapper = new ObjectMapper()
                    .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
            proposalFp = ApprovalGateService.sha256Hex(sortedMapper.writeValueAsString(canonicalForFp));
        } catch (Exception ex) {
            return retryError(500, "proposal_fingerprint_failed", "Failed to compute proposal fingerprint.");
        }

        String approvalIdemKey = "eng-proposal:" + normalizedTaskId + ":" + proposalFp.substring(0, 16);

        // Transition task from failed -> waiting_user so ApprovalGateService can bind PENDING approval
        ObjectNode root;
        try {
            JsonNode parsedCkpt = task.getCheckpointJson() != null && !task.getCheckpointJson().isBlank()
                    ? JSON_MAPPER.readTree(task.getCheckpointJson())
                    : JSON_MAPPER.createObjectNode();
            root = parsedCkpt != null && parsedCkpt.isObject() ? (ObjectNode) parsedCkpt : JSON_MAPPER.createObjectNode();
        } catch (Exception ex) {
            root = JSON_MAPPER.createObjectNode();
        }

        root.put("last_action", "legacy_proposal_recovered");
        root.put("verification", "user_reviewed_manual_chatgpt_response");
        ObjectNode prov = root.putObject("proposal_provenance");
        prov.put("source", "user_reviewed_manual_chatgpt_response");
        prov.put("captured_by_api", false);
        prov.put("reviewed_by_user_id", user.getId());
        prov.put("reviewed_at", now.toString());
        prov.put("review_note", cleanNote);
        prov.put("rationale", truncate(rationale, 500));

        ObjectNode eng = root.has("engineering_delegation") && root.get("engineering_delegation").isObject()
                ? (ObjectNode) root.get("engineering_delegation")
                : root.putObject("engineering_delegation");
        eng.put("status", "waiting_user");
        eng.put("completion_state", "waiting_user");
        ObjectNode step49d = eng.has("step49d") && eng.get("step49d").isObject()
                ? (ObjectNode) eng.get("step49d")
                : eng.putObject("step49d");
        step49d.put("stage", "APPROVAL_IF_REQUIRED");
        step49d.put("status", "waiting_user");
        step49d.put("proposal_fp", proposalFp);
        step49d.put("idempotency_key", approvalIdemKey);

        ObjectNode propObj = step49d.putObject("proposal");
        propObj.put("proposal_fp", proposalFp);
        propObj.put("idempotency_key", approvalIdemKey);
        propObj.put("diff_preview", truncate(diffPreview.toString(), 4000));
        propObj.set("edits", JSON_MAPPER.valueToTree(boundEdits));

        try {
            task.setCheckpointJson(truncate(JSON_MAPPER.writeValueAsString(root), MAX_EXECUTION_STATE_SIZE));
        } catch (Exception ex) {
            return retryError(500, "checkpoint_serialization_failed", "Failed to serialize recovery checkpoint.");
        }

        task.setStatus("waiting_user");
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setFinishedAt(null);
        task.setUpdatedAt(now);
        taskRepository.save(task);

        Map<String, Object> approvalPayload = new LinkedHashMap<>();
        approvalPayload.put("task_id", normalizedTaskId);
        approvalPayload.put("project_id", project.getId());
        approvalPayload.put("proposal_fp", proposalFp);
        approvalPayload.put("edits", boundEdits);

        Map<String, Object> prep = approvalGateService.prepareApproval(
                user,
                normalizedTaskId,
                "guarded_batch_edit",
                String.join(", ", trustedFileHashes.keySet()),
                truncate(diffPreview.toString(), 4000),
                approvalPayload,
                approvalIdemKey,
                "HIGH",
                3600L
        );
        if (!Boolean.TRUE.equals(prep.get("ok"))) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    String.valueOf(prep.getOrDefault("message", "Approval preparation failed"))
            );
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> approvalMap = prep.get("approval") instanceof Map
                ? (Map<String, Object>) prep.get("approval")
                : Map.of();
        String approvalId = String.valueOf(approvalMap.getOrDefault("approval_id", ""));
        String payloadHash = String.valueOf(approvalMap.getOrDefault("payload_hash", ""));

        step49d.put("approval_id", approvalId);
        propObj.put("approval_id", approvalId);
        propObj.put("payload_hash", payloadHash);
        try {
            task.setCheckpointJson(truncate(JSON_MAPPER.writeValueAsString(root), MAX_EXECUTION_STATE_SIZE));
            taskRepository.save(task);
        } catch (Exception ignored) {
        }

        int nextAttempt = actions.stream().mapToInt(AgentTaskAction::getAttempt).max().orElse(0) + 1;
        AgentTaskAction recoveryAction = new AgentTaskAction();
        recoveryAction.setTask(task);
        recoveryAction.setAttempt(nextAttempt);
        recoveryAction.setStep(task.getCurrentStep());
        recoveryAction.setCompleted(true);
        recoveryAction.setTool("recover_legacy_response");
        recoveryAction.setAction("recover_legacy_chatgpt_proposal");
        recoveryAction.setSuccessful(true);
        recoveryAction.setResultStatus("waiting_user");
        recoveryAction.setExecutionState("succeeded");
        recoveryAction.setIdempotencyKey(normalizedKey);
        recoveryAction.setTarget(truncate(
                "approval=" + approvalId + ";fp=" + proposalFp.substring(0, 16) + ";provenance=manual_reviewed",
                255
        ));
        recoveryAction.setCreatedAt(now);
        actionRepository.save(recoveryAction);

        Map<String, Object> result = taskResponse("waiting_user", task);
        result.put("idempotent_replay", false);
        result.put("provenance", "user_reviewed_manual_chatgpt_response");
        result.put("proposal_fp", proposalFp);
        result.put("approval_id", approvalId);
        result.put("payload_hash", payloadHash);
        result.put("trusted_file_hashes", trustedFileHashes);
        result.put("diff_preview", diffPreview.toString());
        result.put("approval", approvalMap);
        result.put("http_status", 200);
        return result;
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
        return claimNextTask(user, workerId, leaseSeconds, null);
    }

    @Transactional
    public Map<String, Object> claimNextTask(
            User user,
            String workerId,
            long leaseSeconds,
            String workspaceSessionId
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

        String normalizedSessionId = workspaceSessionId == null ? "" : workspaceSessionId.trim();
        if (normalizedSessionId.isEmpty()
                || workspaceSessionService == null
                || !workspaceSessionService.isSessionActiveForUser(user.getId(), normalizedSessionId)) {
            return response(
                    false,
                    "workspace_session_required",
                    "A valid active workspaceSessionId is required to claim tasks."
            );
        }

        // 1. Configure PostgreSQL SET LOCAL lock_timeout before the first AgentTask row-lock query
        trySetLockTimeout();

        // 2. Obtain initial candidate time using PostgreSQL clock_timestamp(), not Instant.now()
        Instant now = getCurrentTime();

        // 3. Call the existing findClaimableTasksForUpdate(...)
        List<AgentTask> candidates =
                taskRepository.findClaimableTasksForUpdate(
                        user.getId(),
                        List.of("queued", "running"),
                        now,
                        workerId,
                        PageRequest.of(0, 25)
                );

        AgentTask task = null;
        for (AgentTask candidate : candidates) {
            if (!workspaceSessionService.isTaskAuthorizedForSession(user.getId(), normalizedSessionId, candidate.getTaskId())) {
                continue;
            }
            if (areDependenciesSatisfied(user.getId(), candidate)) {
                task = candidate;
                break;
            }
        }

        if (task == null) {
            return response(true, "no_task", null);
        }

        // 4. After the AgentTask row has actually been locked, obtain a fresh PostgreSQL timestamp
        Instant freshNow = getCurrentTime();

        // 5. Re-check that the task is still claimable. Do not trust the timestamp supplied before waiting for the row lock.
        boolean stillClaimable = ("queued".equals(task.getStatus()) || "running".equals(task.getStatus()))
                && (task.getWorkerId() == null
                    || task.getLeaseExpiresAt() == null
                    || !task.getLeaseExpiresAt().isAfter(freshNow)
                    || workerId.equals(task.getWorkerId()));

        if (!stillClaimable) {
            return response(true, "no_task", null);
        }

        boolean sameWorkerLeaseIsValid =
                workerId.equals(task.getWorkerId())
                        && task.getLeaseExpiresAt() != null
                        && task.getLeaseExpiresAt().isAfter(freshNow);

        // 6. If ownership is being transferred from an expired previous worker, release that task's old HELD file leases
        // through releaseHeldTaskLeases() before assigning the new worker.
        // 9. Do not clean up valid leases when the same worker is simply renewing or continuing its still-valid task ownership.
        if (task.getWorkerId() != null && !sameWorkerLeaseIsValid) {
            cleanupTaskFileLeases(task);
        }

        // 7. Perform the new worker assignment and task lease timestamp update in the same transaction
        task.setStatus("running");

        task.setWorkerId(workerId);
        task.setHeartbeatAt(freshNow);
        task.setLeaseExpiresAt(
                freshNow.plusSeconds(leaseSeconds)
        );
        task.setUpdatedAt(freshNow);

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

        Instant now = getCurrentTime();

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

        // Cleanup held file leases before relinquishing worker ownership
        cleanupTaskFileLeases(task);

        Instant now = getCurrentTime();

        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        task.setUpdatedAt(now);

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

        if (hasActiveWorkerLease(task, getCurrentTime())) {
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

        if (hasActiveWorkerLease(task, getCurrentTime())) {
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

        Instant now = getCurrentTime();

        if ("running".equals(status)
                && hasActiveWorkerLease(task, now)) {

            return response(
                    false,
                    "worker_owns_task",
                    "The autonomous worker currently owns this task."
            );
        }

        // User intervention or pause releases the worker lease.
        if ("paused".equals(status)
                || "waiting_user".equals(status)) {

            boolean hadWorkerOwnership = task.getWorkerId() != null
                    || task.getLeaseExpiresAt() != null;

            if (hadWorkerOwnership) {
                cleanupTaskFileLeases(task);
            }

            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
        }

        task.setStatus(status);
        task.setUpdatedAt(now);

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

        AgentTask task = lockOwnedTask(user, taskId);

        if (task == null) {
            return response(
                    false,
                    "task_not_found",
                    "Task not found for this user."
            );
        }

        Instant now = getCurrentTime();

        if (!"cancelled".equals(finalStatus)
                && hasActiveWorkerLease(task, now)) {

            return response(
                    false,
                    "worker_owns_task",
                    "Only the owning worker can complete or fail this task."
            );
        }

        if ("completed".equals(finalStatus) && hasUnresolvedAction(taskId, user.getId())) {
            return response(
                    false,
                    "unresolved_action_pending",
                    "Cannot complete task while an external action remains unresolved."
            );
        }

        // Relinquishing worker ownership: cleanup held file leases before clearing ownership
        cleanupTaskFileLeases(task);

        task.setStatus(finalStatus);

        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);

        task.setUpdatedAt(now);
        task.setFinishedAt(now);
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

        trySetLockTimeout();

        return taskRepository
                .findByTaskIdAndUserForUpdate(
                        taskId,
                        user.getId()
                )
                .orElse(null);
    }

    private AgentTask lockOwnedTask(User user, String taskId) {
        if (user == null || user.getId() == null || taskId == null || taskId.isBlank()) {
            return null;
        }
        trySetLockTimeout();
        return actionRepository.findByTaskIdAndUserForUpdate(taskId, user.getId())
                .orElseGet(() -> findOwnedTask(user, taskId));
    }

    private boolean hasUnresolvedAction(String taskId, Long userId) {
        return actionRepository
                .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(taskId, userId)
                .stream()
                .anyMatch(a -> "started".equals(a.getExecutionState())
                        || "outcome_unknown".equals(a.getExecutionState()));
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
            if (checkpoint == null || !checkpoint.isObject()) {
                return false;
            }

            String action = checkpoint.path("last_action").asText("");
            String verification = checkpoint.path("verification").asText("");
            String notes = checkpoint.path("notes").isTextual()
                    ? checkpoint.path("notes").asText("")
                    : "";

            if ("captcha_handoff".equals(action)
                    && "pending_user_verification".equals(verification)
                    && notes.contains("CAPTCHA_HANDOFF:")) {
                return true;
            }

            String lowerNotes = notes.toLowerCase();
            boolean looksLikeCaptcha = lowerNotes.contains("captcha")
                    || lowerNotes.contains("recaptcha")
                    || lowerNotes.contains("hcaptcha")
                    || lowerNotes.contains("turnstile")
                    || lowerNotes.contains("verify you are human");

            return "human_intervention_required".equals(action)
                    && ("pending".equals(verification) || "pending_user_verification".equals(verification))
                    && looksLikeCaptcha;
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

        Instant now = getCurrentTime();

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
        return recordWorkerAction(
                user,
                taskId,
                workerId,
                toolName,
                actionName,
                actionResult,
                null,
                null,
                null
        );
    }

    @Transactional
    public Map<String, Object> recordWorkerAction(
            User user,
            String taskId,
            String workerId,
            String toolName,
            String actionName,
            Map<String, Object> actionResult,
            String idempotencyKey,
            String executionState,
            String target
    ) {

        workerId = workerId == null ? "" : workerId.trim();

        if (workerId.isEmpty() || workerId.length() > 100) {
            return response(false, "invalid_worker_id", null);
        }

        String normalizedKey = idempotencyKey == null || idempotencyKey.isBlank()
                ? null
                : truncate(idempotencyKey.trim(), 128);
        String normalizedState = executionState == null || executionState.isBlank()
                ? null
                : executionState.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalizedState != null
                && !Set.of("started", "succeeded", "failed", "outcome_unknown").contains(normalizedState)) {
            return response(false, "invalid_execution_state", null);
        }

        trySetLockTimeout();

        AgentTask task = actionRepository.findByTaskIdAndUserForUpdate(taskId, user.getId())
                .orElseGet(() -> findOwnedTask(user, taskId));

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = getCurrentTime();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        Map<String, Object> safeResult =
                actionResult == null
                        ? Map.of()
                        : actionResult;

        String normalizedTool = truncate(toolName, 100);
        String normalizedAction = truncate(actionName, 100);
        String normalizedTarget = target == null || target.isBlank() ? null : truncate(target.trim(), 255);

        if (autonomyClassificationService != null && !"failed".equals(normalizedState)) {
            com.aiforge.backend.entity.EngineeringTaskPolicy policy = engineeringPolicyService != null
                    ? engineeringPolicyService.findPolicyByTaskId(taskId).orElse(null)
                    : null;
            AutonomyClassificationService.ActionTier tier = autonomyClassificationService.classifyAction(
                    autonomyClassificationService.getDefaultMode(),
                    normalizedTool,
                    normalizedAction,
                    policy
            );
            if (tier != AutonomyClassificationService.ActionTier.AUTO_EXECUTE) {
                boolean hasApproved = false;
                if (approvalRequestRepository != null) {
                    hasApproved = approvalRequestRepository
                            .findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(taskId, user.getId())
                            .stream()
                            .anyMatch(ar -> ar.getStatus() == com.aiforge.backend.entity.ApprovalState.APPROVED
                                    || ar.getStatus() == com.aiforge.backend.entity.ApprovalState.EXECUTING);
                }
                if (!hasApproved) {
                    return response(
                            false,
                            "approval_required_by_autonomy_policy",
                            "Action '" + normalizedTool + "/" + normalizedAction + "' (" + tier.name() + ") requires an approved ApprovalRequest."
                    );
                }
            }
        }
        String resultStatus = truncate(
                String.valueOf(safeResult.getOrDefault("status", "unknown")),
                100
        );

        List<AgentTaskAction> existingActions =
                actionRepository
                        .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
                                taskId,
                                user.getId()
                        );

        if (normalizedKey != null) {
            AgentTaskAction existing = actionRepository
                    .findByTask_TaskIdAndIdempotencyKey(taskId, normalizedKey)
                    .orElse(null);
            if (existing != null) {
                boolean sameTool = Objects.equals(normalizedTool, existing.getTool());
                boolean sameAction = Objects.equals(normalizedAction, existing.getAction());
                boolean sameTarget = normalizedTarget == null
                        || existing.getTarget() == null
                        || Objects.equals(normalizedTarget, existing.getTarget());
                if (!sameTool || !sameAction || !sameTarget) {
                    return response(false, "idempotency_conflict", "Idempotency key already bound to a different action.");
                }

                if ("started".equals(normalizedState) || normalizedState == null) {
                    Map<String, Object> replay = response(true, "action_intent_exists", null);
                    replay.put("idempotent_replay", true);
                    replay.put("attempt", existing.getAttempt());
                    replay.put("completed", existing.isCompleted());
                    replay.put("current_step", task.getCurrentStep());
                    replay.put("idempotency_key", existing.getIdempotencyKey());
                    replay.put("execution_state", existing.getExecutionState());
                    return replay;
                }

                String currentState = existing.getExecutionState();
                if ("succeeded".equals(currentState) || "failed".equals(currentState)) {
                    if (currentState.equals(normalizedState)) {
                        Map<String, Object> replay = response(true, "action_intent_exists", null);
                        replay.put("idempotent_replay", true);
                        replay.put("attempt", existing.getAttempt());
                        replay.put("completed", existing.isCompleted());
                        replay.put("current_step", task.getCurrentStep());
                        replay.put("idempotency_key", existing.getIdempotencyKey());
                        replay.put("execution_state", currentState);
                        return replay;
                    }
                    Map<String, Object> immutable = response(
                            false,
                            "action_state_immutable",
                            "Finalized action state cannot be overwritten."
                    );
                    immutable.put("idempotency_key", existing.getIdempotencyKey());
                    immutable.put("execution_state", currentState);
                    return immutable;
                }

                boolean finalizedSuccess = "succeeded".equals(normalizedState);
                boolean finalizedComplete = finalizedSuccess || "failed".equals(normalizedState);
                existing.setExecutionState(normalizedState);
                existing.setSuccessful(finalizedSuccess);
                existing.setCompleted(finalizedComplete);
                existing.setResultStatus(resultStatus);
                if (normalizedTarget != null && existing.getTarget() == null) {
                    existing.setTarget(normalizedTarget);
                }
                actionRepository.save(existing);

                task.setUpdatedAt(now);
                taskRepository.save(task);

                Map<String, Object> updated = response(true, "action_updated", null);
                updated.put("attempt", existing.getAttempt());
                updated.put("completed", existing.isCompleted());
                updated.put("current_step", task.getCurrentStep());
                updated.put("idempotency_key", existing.getIdempotencyKey());
                updated.put("execution_state", existing.getExecutionState());
                return updated;
            }

            if ("started".equals(normalizedState)) {
                boolean hasUnresolved = existingActions.stream().anyMatch(a ->
                        "started".equals(a.getExecutionState())
                                || "outcome_unknown".equals(a.getExecutionState())
                );
                if (hasUnresolved) {
                    return response(
                            false,
                            "unresolved_action_pending",
                            "Cannot start a new mutating action while an earlier action has an unresolved outcome."
                    );
                }
            }
        }

        boolean successful = normalizedState != null
                ? "succeeded".equals(normalizedState)
                : Boolean.TRUE.equals(safeResult.get("ok"));
        boolean completed = normalizedState != null
                ? ("succeeded".equals(normalizedState) || "failed".equals(normalizedState))
                : successful;

        int attempt = existingActions.size() + 1;

        AgentTaskAction action = new AgentTaskAction();

        action.setTask(task);
        action.setAttempt(attempt);
        action.setStep(Math.max(1, task.getCurrentStep()));

        action.setCompleted(completed);
        action.setSuccessful(successful);

        action.setTool(normalizedTool);
        action.setAction(normalizedAction);
        action.setResultStatus(resultStatus);
        action.setIdempotencyKey(normalizedKey);
        action.setExecutionState(normalizedState != null ? normalizedState : (successful ? "succeeded" : "failed"));
        action.setTarget(normalizedTarget);

        action.setCreatedAt(now);

        actionRepository.save(action);

        // An action is not necessarily an entire execution step.
        // Therefore currentStep is deliberately NOT incremented here.

        task.setUpdatedAt(now);
        taskRepository.save(task);

        Map<String, Object> result =
                response(true, "action_recorded", null);

        result.put("attempt", attempt);
        result.put("completed", completed);
        result.put("current_step", task.getCurrentStep());
        if (action.getIdempotencyKey() != null) {
            result.put("idempotency_key", action.getIdempotencyKey());
        }
        if (action.getExecutionState() != null) {
            result.put("execution_state", action.getExecutionState());
        }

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

        Instant now = getCurrentTime();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        if ("paused".equals(status)
                || "waiting_user".equals(status)) {

            boolean hadWorkerOwnership = task.getWorkerId() != null
                    || task.getLeaseExpiresAt() != null;

            if (hadWorkerOwnership) {
                cleanupTaskFileLeases(task);
            }

            task.setWorkerId(null);
            task.setHeartbeatAt(null);
            task.setLeaseExpiresAt(null);
        }

        task.setStatus(status);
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

        AgentTask task = findOwnedTask(user, id);

        if (task == null) {
            return response(false, "task_not_found", "Task not found.");
        }

        if (!"waiting_user".equals(task.getStatus())) {
            return response(false, "task_not_waiting_for_user",
                    "Task is not waiting for a reply.");
        }

        Instant now = getCurrentTime();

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

        AgentTask task = findOwnedTask(user, normalizedTaskId);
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

        Instant now = getCurrentTime();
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

        Instant now = getCurrentTime();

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

                    if (!incomingCheckpoint.has("conversation_id")
                            && previousCheckpoint.has("conversation_id")) {
                        incomingCheckpoint.set(
                                "conversation_id",
                                previousCheckpoint.get("conversation_id").deepCopy()
                        );
                    }

                    for (String preservedKey : List.of("browser_tab_id", "browser_type", "current_url")) {
                        if (!incomingCheckpoint.has(preservedKey) && previousCheckpoint.has(preservedKey)) {
                            incomingCheckpoint.set(
                                    preservedKey,
                                    previousCheckpoint.get(preservedKey).deepCopy()
                            );
                        }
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

        Instant now = getCurrentTime();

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

        AgentTask task = lockOwnedTask(user, taskId);

        if (task == null) {
            return response(false, "task_not_found", null);
        }

        Instant now = getCurrentTime();

        if (!hasValidWorkerLease(task, workerId, now)) {
            return response(false, "lease_not_owned", null);
        }

        if ("completed".equals(finalStatus) && hasUnresolvedAction(taskId, user.getId())) {
            return response(
                    false,
                    "unresolved_action_pending",
                    "Cannot complete task while an external action remains unresolved."
            );
        }

        // Relinquishing worker ownership: cleanup held file leases before clearing ownership
        cleanupTaskFileLeases(task);

        task.setStatus(finalStatus);
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);

        task.setUpdatedAt(now);
        task.setFinishedAt(now);

        taskRepository.save(task);

        persistTaskOutcomeToConversation(user, task, finalStatus);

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
        Long linkedConversationId = extractConversationId(task.getCheckpointJson());
        if (linkedConversationId != null) {
            map.put("conversation_id", linkedConversationId);
        }
        map.put("goal", task.getGoal());
        map.put("status", task.getStatus());
        map.put("task_type", task.getTaskType());
        if (engineeringPolicyService != null) {
            Map<String, Object> policyMap = engineeringPolicyService.getPolicyMapForTask(task.getTaskId());
            if (policyMap != null) {
                map.put("engineering_policy", policyMap);
            }
        }
        map.put("parent_task_id", task.getParentTaskId());
        map.put("depends_on", parseDependencyIds(task.getDependsOnJson()));
        map.put("execution_stage_json", task.getExecutionStageJson());
        if (approvalRequestRepository != null) {
            List<com.aiforge.backend.entity.ApprovalRequest> pendingApprovals = approvalRequestRepository
                    .findByTask_TaskIdAndStatusOrderByCreatedAtAsc(
                            task.getTaskId(),
                            com.aiforge.backend.entity.ApprovalState.PENDING
                    );
            map.put("pending_approval_count", pendingApprovals.size());
            map.put("requires_approval", !pendingApprovals.isEmpty());
            map.put("pending_approvals", pendingApprovals.stream().map(ar -> {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("approval_id", ar.getApprovalId());
                am.put("task_id", task.getTaskId());
                am.put("action_type", ar.getActionType());
                am.put("resource_or_destination", ar.getResourceOrDestination());
                am.put("action_preview", ar.getActionPreview());
                am.put("payload_hash", ar.getPayloadHash());
                am.put("risk_level", ar.getRiskLevel().name());
                am.put("status", ar.getStatus().name());
                am.put("confirmation_step", ar.getConfirmationStep());
                am.put("required_confirmations", ar.getRequiredConfirmations());
                am.put("expires_at", ar.getExpiresAt().toString());
                return am;
            }).toList());
        }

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

            if (approvalRequestRepository != null && task.getUser() != null) {
                List<com.aiforge.backend.entity.ApprovalRequest> allApprovals = approvalRequestRepository
                        .findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(task.getTaskId(), task.getUser().getId());
                map.put("approvals", allApprovals.stream().map(ar -> {
                    Map<String, Object> am = new LinkedHashMap<>();
                    am.put("approval_id", ar.getApprovalId());
                    am.put("task_id", task.getTaskId());
                    am.put("action_type", ar.getActionType());
                    am.put("resource_or_destination", ar.getResourceOrDestination());
                    am.put("action_preview", ar.getActionPreview());
                    am.put("payload_hash", ar.getPayloadHash());
                    am.put("risk_level", ar.getRiskLevel().name());
                    am.put("status", ar.getStatus().name());
                    am.put("confirmation_step", ar.getConfirmationStep());
                    am.put("required_confirmations", ar.getRequiredConfirmations());
                    am.put("expires_at", ar.getExpiresAt().toString());
                    am.put("decided_at", ar.getDecidedAt() != null ? ar.getDecidedAt().toString() : null);
                    am.put("execution_state", ar.getExecutionState());
                    return am;
                }).toList());
            }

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

                if (action.getIdempotencyKey() != null) {
                    item.put("idempotency_key", action.getIdempotencyKey());
                }
                if (action.getExecutionState() != null) {
                    item.put("execution_state", action.getExecutionState());
                }
                if (action.getTarget() != null) {
                    item.put("target", action.getTarget());
                }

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

    private Long extractConversationId(String checkpointJson) {
        if (checkpointJson == null || checkpointJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON_MAPPER.readTree(checkpointJson);
            if (node != null && node.has("conversation_id") && node.get("conversation_id").canConvertToLong()) {
                long id = node.get("conversation_id").asLong();
                return id > 0 ? id : null;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private void persistTaskOutcomeToConversation(User user, AgentTask task, String finalStatus) {
        if (conversationRepository == null || messageRepository == null || user == null || task == null) {
            return;
        }
        Long convId = extractConversationId(task.getCheckpointJson());
        if (convId == null) {
            return;
        }
        Optional<Conversation> convOpt = conversationRepository.findByIdAndUserEmail(convId, user.getEmail());
        if (convOpt.isEmpty()) {
            return;
        }
        String taskMarker = "Task ID: " + task.getTaskId();
        String statusMarker = "Status: " + finalStatus;
        List<Message> existingMessages = messageRepository.findByConversationIdOrderByCreatedAtAsc(convId);
        boolean alreadyPersisted = existingMessages.stream()
                .filter(m -> "AI".equalsIgnoreCase(m.getRole()))
                .map(Message::getContent)
                .filter(Objects::nonNull)
                .anyMatch(c -> c.contains(taskMarker) && c.contains(statusMarker));
        if (alreadyPersisted) {
            return;
        }

        String formatted = formatTaskOutcomeMessage(task, finalStatus);
        messageRepository.save(new Message(
                null,
                convOpt.get(),
                "AI",
                formatted,
                LocalDateTime.now()
        ));
    }

    private String formatTaskOutcomeMessage(AgentTask task, String finalStatus) {
        StringBuilder sb = new StringBuilder();
        sb.append("Autonomous Task Update\n");
        sb.append("Task ID: ").append(task.getTaskId()).append("\n");
        sb.append("Status: ").append(finalStatus);
        if (task.getCurrentStepDescription() != null && !task.getCurrentStepDescription().isBlank()) {
            sb.append("\nStep: ").append(task.getCurrentStepDescription());
        }

        String finalAnswer = "";
        String verification = "";
        List<String> sourceUrls = new ArrayList<>();
        if (task.getCheckpointJson() != null && !task.getCheckpointJson().isBlank()) {
            try {
                JsonNode cp = JSON_MAPPER.readTree(task.getCheckpointJson());
                if (cp != null && cp.isObject()) {
                    for (String key : List.of("final_answer", "summary", "result", "notes")) {
                        if (cp.hasNonNull(key)) {
                            String candidate = cp.get(key).asText("").trim();
                            if (!candidate.isBlank() && !isBareEvidenceStub(candidate)) {
                                finalAnswer = candidate;
                                break;
                            }
                        }
                    }
                    if (cp.hasNonNull("verification")) {
                        verification = cp.get("verification").asText("").trim();
                    }
                    if (cp.has("source_urls") && cp.get("source_urls").isArray()) {
                        for (JsonNode urlNode : cp.get("source_urls")) {
                            String url = urlNode.asText("").trim();
                            if ((url.startsWith("http://") || url.startsWith("https://")) && !sourceUrls.contains(url)) {
                                sourceUrls.add(url);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Fall back to transparent delivery notice if checkpoint JSON is unreadable.
            }
        }

        if (!finalAnswer.isBlank()) {
            sb.append("\n\n").append(finalAnswer);
        } else if ("completed".equals(finalStatus)) {
            sb.append("\n\nTask completed, but no synthesized final answer was recorded by the worker.");
            if (!verification.isBlank()) {
                sb.append("\nVerification: ").append(verification);
            }
        }

        if (!sourceUrls.isEmpty()) {
            sb.append("\n\nSources:");
            for (String url : sourceUrls) {
                sb.append("\n- ").append(url);
            }
        }

        return sb.toString();
    }

    private boolean isBareEvidenceStub(String text) {
        return text.matches("^[a-z0-9_]+:\\s*[a-z0-9_]+$");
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

    @Transactional
    public Map<String, Object> updateTaskDependencies(User user, String taskId, List<String> dependsOnTaskIds) {
        if (user == null || user.getId() == null) {
            return response(false, "invalid_user", "Authenticated user is required.");
        }
        AgentTask task = taskRepository.findByTaskIdAndUserForUpdate(taskId, user.getId()).orElse(null);
        if (task == null) {
            return response(false, "task_not_found", "Task not found or not owned by user.");
        }
        if (TERMINAL_STATUSES.contains(task.getStatus())) {
            return response(false, "task_terminal", "Cannot update dependencies on a terminal task.");
        }
        List<String> normalized = normalizeDependencyIds(dependsOnTaskIds);
        for (String depId : normalized) {
            if (depId.equals(task.getTaskId())) {
                return response(false, "dependency_cycle", "A task cannot depend on itself.");
            }
            Optional<AgentTask> depOpt = taskRepository.findByTaskIdAndUser_Id(depId, user.getId());
            if (depOpt.isEmpty()) {
                return response(false, "dependency_task_not_found", "Dependency task not found or not owned by user: " + depId);
            }
            if (task.getProject() != null) {
                Long depProj = depOpt.get().getProject() != null ? depOpt.get().getProject().getId() : null;
                if (!Objects.equals(task.getProject().getId(), depProj)) {
                    return response(false, "cross_project_dependency", "Dependency task belongs to a different project scope: " + depId);
                }
            }
            if (wouldCreateDependencyCycle(user.getId(), task.getTaskId(), depId)) {
                return response(false, "dependency_cycle", "Adding dependency " + depId + " would create a cycle.");
            }
        }
        try {
            task.setDependsOnJson(normalized.isEmpty() ? null : JSON_MAPPER.writeValueAsString(normalized));
        } catch (Exception e) {
            return response(false, "invalid_dependencies", "Failed to serialize dependency IDs.");
        }
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);
        return taskResponse("dependencies_updated", task);
    }

    private List<String> normalizeDependencyIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (String id : raw) {
            if (id != null && !id.isBlank()) {
                set.add(id.trim());
            }
        }
        return List.copyOf(set);
    }

    private List<String> parseDependencyIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = JSON_MAPPER.readTree(json);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (JsonNode item : node) {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    out.add(item.asText().trim());
                }
            }
            return List.copyOf(out);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private boolean areDependenciesSatisfied(Long userId, AgentTask candidate) {
        if (candidate.getParentTaskId() != null && !candidate.getParentTaskId().isBlank()) {
            Optional<AgentTask> parentOpt = taskRepository.findByTaskIdAndUser_Id(candidate.getParentTaskId(), userId);
            if (parentOpt.isEmpty()) {
                return false;
            }
            String parentStatus = parentOpt.get().getStatus();
            if ("failed".equals(parentStatus) || "cancelled".equals(parentStatus)) {
                return false;
            }
        }
        List<String> deps = parseDependencyIds(candidate.getDependsOnJson());
        for (String depId : deps) {
            Optional<AgentTask> depOpt = taskRepository.findByTaskIdAndUser_Id(depId, userId);
            if (depOpt.isEmpty() || !"completed".equals(depOpt.get().getStatus())) {
                return false;
            }
        }
        return true;
    }

    private boolean wouldCreateDependencyCycle(Long userId, String sourceTaskId, String newDepId) {
        java.util.Set<String> visited = new java.util.HashSet<>();
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        stack.push(newDepId);
        while (!stack.isEmpty()) {
            String current = stack.pop();
            if (current.equals(sourceTaskId)) {
                return true;
            }
            if (!visited.add(current)) {
                continue;
            }
            Optional<AgentTask> taskOpt = taskRepository.findByTaskIdAndUser_Id(current, userId);
            if (taskOpt.isPresent()) {
                for (String next : parseDependencyIds(taskOpt.get().getDependsOnJson())) {
                    stack.push(next);
                }
            }
        }
        return false;
    }
}
