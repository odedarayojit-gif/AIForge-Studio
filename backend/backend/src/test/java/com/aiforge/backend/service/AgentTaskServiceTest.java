
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Conversation;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ConversationRepository;
import com.aiforge.backend.repository.MessageRepository;
import com.aiforge.backend.repository.ProjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentTaskServiceTest {

    private AgentTaskRepository taskRepository;
    private AgentTaskActionRepository actionRepository;
    private ProjectFileLeaseService projectFileLeaseService;
    private WorkspaceSessionService workspaceSessionService;
    private AgentTaskService taskService;
    private Project project;

    @BeforeEach
    void setUp() {

        taskRepository = mock(AgentTaskRepository.class);
        actionRepository = mock(AgentTaskActionRepository.class);
        projectFileLeaseService = mock(ProjectFileLeaseService.class);
        when(projectFileLeaseService.getCurrentTime()).thenAnswer(inv -> Instant.now());
        workspaceSessionService = new WorkspaceSessionService();

        taskService = new AgentTaskService(
                taskRepository,
                actionRepository,
                null,
                projectFileLeaseService
        );
        org.springframework.test.util.ReflectionTestUtils.setField(taskService, "workspaceSessionService", workspaceSessionService);

        project = new Project();
        project.setId(99L);
    }

    private User createUser() {

        User user = new User();
        user.setId(1L);

        return user;
    }

    private AgentTask createTask(
            User user,
            String status,
            String goal
    ) {

        AgentTask task = new AgentTask();

        task.setTaskId("task-001");
        task.setUser(user);
        task.setGoal(goal);
        task.setStatus(status);

        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());

        task.setCurrentStep(2);
        task.setCurrentStepDescription("Previous execution step");

        return task;
    }

    // ========================================
    // TEST 1
    // WAITING USER TASK CANNOT BE RESUMED
    // THROUGH GENERIC RESUME
    // ========================================

    @Test
    void shouldNotResumeWaitingUserTask() {

        User user = createUser();

        AgentTask task = createTask(
                user,
                "waiting_user",
                "Complete website setup"
        );

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of(task));

        Map<String, Object> result =
                taskService.resumeTask(user);

        assertEquals(false, result.get("ok"));
        assertEquals("waiting_for_user", result.get("status"));

        assertEquals("waiting_user", task.getStatus());

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 2
    // PAUSED TASK CAN BE RESUMED
    // ========================================

    @Test
    void shouldResumePausedTask() {

        User user = createUser();

        AgentTask task = createTask(
                user,
                "paused",
                "Complete website setup"
        );

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of(task));

        Map<String, Object> result =
                taskService.resumeTask(user);

        assertEquals(true, result.get("ok"));
        assertEquals("queued", result.get("status"));

        assertEquals("queued", task.getStatus());

        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 3
    // ALREADY RUNNING TASK IS NOT RESET
    // ========================================

    @Test
    void shouldNotModifyAlreadyRunningTask() {

        User user = createUser();

        AgentTask task = createTask(
                user,
                "running",
                "Complete website setup"
        );

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of(task));

        Map<String, Object> result =
                taskService.resumeTask(user);

        assertEquals(true, result.get("ok"));
        assertEquals("already_running", result.get("status"));

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 4
    // SAME GOAL CANNOT BYPASS WAITING USER
    // ========================================

    @Test
    void shouldNotRestartWaitingTaskWithSameGoal() {

        User user = createUser();

        String goal = "Complete website setup";

        AgentTask task = createTask(
                user,
                "waiting_user",
                goal
        );

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of(task));

        Map<String, Object> result =
                taskService.startTask(user, goal);

        assertEquals(false, result.get("ok"));
        assertEquals("waiting_for_user", result.get("status"));

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 5
    // SAME RUNNING GOAL DOES NOT CREATE
    // ANOTHER TASK
    // ========================================

    @Test
    void shouldNotCreateDuplicateRunningTask() {

        User user = createUser();

        String goal = "Complete website setup";

        AgentTask task = createTask(
                user,
                "running",
                goal
        );

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of(task));

        Map<String, Object> result =
                taskService.startTask(user, goal);

        assertEquals(true, result.get("ok"));
        assertEquals("already_running", result.get("status"));

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 6
    // DIFFERENT GOALS CAN BE QUEUED IN PARALLEL
    // ========================================

    @Test
    void shouldQueueDifferentGoalWhileAnotherTaskIsActive() {

        User user = createUser();

        AgentTask existingTask = createTask(
                user,
                "running",
                "Complete website setup"
        );

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of(existingTask));

        Map<String, Object> result =
                taskService.startTask(
                        user,
                        "Build another application"
                );

        assertEquals(true, result.get("ok"));
        assertEquals("queued", result.get("status"));
        verify(taskRepository).save(any(AgentTask.class));
    }

    @Test
    void shouldQueueNewTaskForAutonomousWorker() {

        User user = createUser();

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                        eq(1L),
                        anyCollection()
                ))
                .thenReturn(java.util.List.of());

        Map<String, Object> result =
                taskService.startTask(
                        user,
                        "Build a website"
                );

        org.mockito.ArgumentCaptor<AgentTask> captor =
                org.mockito.ArgumentCaptor.forClass(AgentTask.class);

        verify(taskRepository).save(captor.capture());

        assertEquals(true, result.get("ok"));
        assertEquals("queued", result.get("status"));

        assertEquals(
                "queued",
                captor.getValue().getStatus()
        );
    }


    @Test
    void shouldReturnAllActiveTasksForDashboard() {
        User user = createUser();
        AgentTask first = createTask(user, "running", "Research task");
        AgentTask second = createTask(user, "queued", "Build task");
        second.setTaskId("task-002");

        when(taskRepository
                .findAllByUser_IdAndStatusInOrderByCreatedAtDesc(eq(1L), anyCollection()))
                .thenReturn(java.util.List.of(first, second));

        Map<String, Object> result = taskService.inspect(user, 10);

        assertEquals(true, result.get("ok"));
        assertEquals(2, ((java.util.List<?>) result.get("active_tasks")).size());
        assertNotNull(result.get("active_task"));
    }

    @Test
    void shouldInspectTaskByIdWithinAuthenticatedOwner() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Build task");

        when(taskRepository.findByTaskIdAndUser_Id("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.getTask(user, "task-001");

        assertEquals(true, result.get("ok"));
        assertEquals("task-001", ((Map<?, ?>) result.get("task")).get("task_id"));
        verify(taskRepository).findByTaskIdAndUser_Id("task-001", 1L);
    }


    @Test
    void shouldImportExternalAiResponseAndRequeueSameTask() {
        User user = createUser();
        AgentTask task = createTask(
                user,
                "waiting_user",
                "Implement the agreed software feature"
        );
        task.setCheckpointJson("{\"version\":1,\"current_step\":2,"
                + "\"last_action\":\"external_ai_handoff\","
                + "\"verification\":\"awaiting_external_ai_response\","
                + "\"notes\":\"EXTERNAL_AI_HANDOFF: Need a coding review.\"}");

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.submitExternalAiResponse(
                user,
                "task-001",
                "chatgpt",
                "Review the implementation and identify missing tests."
        );

        assertEquals(true, result.get("ok"));
        assertEquals("queued", result.get("status"));
        assertEquals("CHATGPT", result.get("provider"));
        assertEquals("queued", task.getStatus());
        assertNull(task.getWorkerId());
        assertNull(task.getLeaseExpiresAt());
        assertTrue(task.getCheckpointJson().contains("external_ai_response_received"));
        assertTrue(task.getCheckpointJson().contains("Review the implementation"));
        assertTrue(task.getCheckpointJson().contains("external_ai_response_requires_validation"));
        verify(taskRepository).save(task);
    }

    @Test
    void shouldRejectExternalAiResponseForCaptchaHandoff() {
        User user = createUser();
        AgentTask task = createTask(
                user,
                "waiting_user",
                "Inspect the requested website"
        );
        task.setCheckpointJson("{\"version\":1,\"current_step\":2,"
                + "\"last_action\":\"captcha_handoff\","
                + "\"verification\":\"pending_user_verification\","
                + "\"notes\":\"CAPTCHA_HANDOFF: Complete verification manually.\"}");

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.submitExternalAiResponse(
                user,
                "task-001",
                "GEMINI",
                "Some response"
        );

        assertEquals(false, result.get("ok"));
        assertEquals("not_external_ai_handoff", result.get("status"));
        assertEquals("waiting_user", task.getStatus());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldRejectExternalAiResponseWhenTaskIsNotWaitingForUser() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Build a website");

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.submitExternalAiResponse(
                user,
                "task-001",
                "CHATGPT",
                "Some response"
        );

        assertEquals(false, result.get("ok"));
        assertEquals("task_not_waiting_for_user", result.get("status"));
        verify(taskRepository, never()).save(any(AgentTask.class));
    }


    @Test
    void shouldRemoveExternalAiPayloadOnlyWhenWorkerMarksItConsumed() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Continue the implementation");
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(120));
        task.setCheckpointJson("{\"version\":1,\"current_step\":2,"
                + "\"last_action\":\"external_ai_response_received\","
                + "\"verification\":\"external_ai_response_requires_validation\","
                + "\"external_ai_response\":{\"provider\":\"CHATGPT\","
                + "\"content\":\"large candidate payload\"}}");

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.saveWorkerCheckpoint(
                user,
                "task-001",
                "worker-1",
                "{\"version\":1,\"current_step\":2,"
                        + "\"last_action\":\"external_ai_response_validated\","
                        + "\"verification\":\"reviewed\","
                        + "\"notes\":\"Saved verified findings and next action.\","
                        + "\"external_ai_response_consumed\":true}"
        );

        assertEquals(true, result.get("ok"));
        assertFalse(task.getCheckpointJson().contains("large candidate payload"));
        assertTrue(task.getCheckpointJson().contains("Saved verified findings"));
        verify(taskRepository).save(task);
    }


    @Test
    void shouldRequireCheckpointSummaryBeforeConsumingExternalResponse() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Continue the implementation");
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(120));
        task.setCheckpointJson("{\"version\":1,\"current_step\":2,"
                + "\"last_action\":\"external_ai_response_received\","
                + "\"verification\":\"external_ai_response_requires_validation\","
                + "\"external_ai_response\":{\"provider\":\"CHATGPT\","
                + "\"content\":\"large candidate payload\"}}");

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.saveWorkerCheckpoint(
                user,
                "task-001",
                "worker-1",
                "{\"version\":1,\"current_step\":2,"
                        + "\"last_action\":\"external_ai_response_validated\","
                        + "\"verification\":\"reviewed\","
                        + "\"external_ai_response_consumed\":true}"
        );

        assertEquals(false, result.get("ok"));
        assertEquals("external_ai_response_summary_required", result.get("status"));
        assertTrue(task.getCheckpointJson().contains("large candidate payload"));
        verify(taskRepository, never()).save(any(AgentTask.class));
    }


    @Test
    void shouldExposeExternalAiHandoffFlagInActiveTaskSummary() {
        User user = createUser();
        AgentTask task = createTask(
                user,
                "waiting_user",
                "Continue the software task with ChatGPT"
        );
        task.setCheckpointJson("{\"version\":1,\"current_step\":2,"
                + "\"last_action\":\"external_ai_handoff\","
                + "\"verification\":\"awaiting_external_ai_response\"}");

        when(taskRepository.findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                eq(1L), anyCollection()))
                .thenReturn(java.util.List.of(task));

        Map<String, Object> result = taskService.inspect(user, 8);
        Map<?, ?> activeTask = (Map<?, ?>) ((java.util.List<?>) result.get("active_tasks")).get(0);

        assertEquals(true, result.get("ok"));
        assertEquals(true, activeTask.get("requires_external_ai_response"));
    }

    // ========================================
    // FILE LEASE CLEANUP INTEGRATION TESTS
    // ========================================

    @Test
    void shouldRequestCleanupWhenFinishingWorkerTask() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Task in progress");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.finishWorkerTask(user, "task-001", "worker-1", "completed");

        assertEquals(true, result.get("ok"));
        assertEquals("completed", result.get("status"));
        assertEquals("completed", task.getStatus());
        assertNull(task.getWorkerId());

        verify(projectFileLeaseService).releaseHeldTaskLeases(99L, "task-001");
        verify(taskRepository).save(task);
    }

    @Test
    void shouldAbortFinishWorkerTaskIfCleanupFails() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Task in progress");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));
        when(projectFileLeaseService.releaseHeldTaskLeases(99L, "task-001"))
                .thenThrow(new RuntimeException("Simulated cleanup failure"));

        assertThrows(RuntimeException.class, () ->
                taskService.finishWorkerTask(user, "task-001", "worker-1", "completed")
        );

        assertEquals("running", task.getStatus());
        assertEquals("worker-1", task.getWorkerId());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldRequestCleanupWhenFinishingTaskCancelled() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Task to cancel");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.finishTask(user, "task-001", "cancelled");

        assertEquals(true, result.get("ok"));
        assertEquals("cancelled", result.get("status"));
        assertEquals("cancelled", task.getStatus());
        assertNull(task.getWorkerId());

        verify(projectFileLeaseService).releaseHeldTaskLeases(99L, "task-001");
        verify(taskRepository).save(task);
    }

    @Test
    void shouldRequestCleanupWhenSetStatusRelinquishesOwnership() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Task to pause");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.setStatus(user, "task-001", "paused");

        assertEquals(true, result.get("ok"));
        assertEquals("paused", result.get("status"));
        assertEquals("paused", task.getStatus());
        assertNull(task.getWorkerId());

        verify(projectFileLeaseService).releaseHeldTaskLeases(99L, "task-001");
        verify(taskRepository).save(task);
    }

    @Test
    void shouldRequestCleanupWhenSetWorkerStatusRelinquishesOwnership() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Task waiting for user");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.setWorkerStatus(user, "task-001", "worker-1", "waiting_user");

        assertEquals(true, result.get("ok"));
        assertEquals("waiting_user", result.get("status"));
        assertEquals("waiting_user", task.getStatus());
        assertNull(task.getWorkerId());

        verify(projectFileLeaseService).releaseHeldTaskLeases(99L, "task-001");
        verify(taskRepository).save(task);
    }

    @Test
    void shouldNotTriggerCleanupWhenStatusUpdateDoesNotRelinquishOwnership() {
        User user = createUser();
        AgentTask task = createTask(user, "queued", "Queued task");
        task.setProject(project);

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.setStatus(user, "task-001", "queued");

        assertEquals(true, result.get("ok"));
        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
        verify(taskRepository).save(task);
    }

    @Test
    void shouldNotTriggerCleanupDuringRunningProgressOrAction() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Active running task");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        taskService.setWorkerCurrentStep(user, "task-001", "worker-1", 3, "New step");
        taskService.recordWorkerAction(user, "task-001", "worker-1", "browser", "click", Map.of("ok", true));

        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
    }

    @Test
    void shouldAbortSetStatusIfCleanupFails() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Task to pause");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));
        when(projectFileLeaseService.releaseHeldTaskLeases(99L, "task-001"))
                .thenThrow(new RuntimeException("Simulated cleanup failure"));

        assertThrows(RuntimeException.class, () ->
                taskService.setStatus(user, "task-001", "paused")
        );

        assertEquals("running", task.getStatus());
        assertEquals("worker-1", task.getWorkerId());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldNotTriggerRedundantCleanupOnRepeatedPauseWithoutWorkerOwnership() {
        User user = createUser();
        AgentTask task = createTask(user, "paused", "Already paused task");
        task.setProject(project);
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.setStatus(user, "task-001", "paused");

        assertEquals(true, result.get("ok"));
        assertEquals("paused", result.get("status"));
        // Redundant cleanup must NOT be triggered when worker ownership was already absent
        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
        verify(taskRepository).save(task);
    }

    @Test
    void shouldNotTriggerRedundantCleanupOnRepeatedWaitingUserWithoutWorkerOwnership() {
        User user = createUser();
        AgentTask task = createTask(user, "waiting_user", "Already waiting user task");
        task.setProject(project);
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.setStatus(user, "task-001", "waiting_user");

        assertEquals(true, result.get("ok"));
        assertEquals("waiting_user", result.get("status"));
        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
        verify(taskRepository).save(task);
    }

    @Test
    void shouldFailWhenDependencyMissingOnReleaseWithoutCallingRowLockQuery() {
        User user = createUser();

        AgentTaskService noLeaseService = new AgentTaskService(
                taskRepository,
                actionRepository,
                null,
                (ProjectFileLeaseService) null
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                noLeaseService.releaseTask(user, "task-001", "worker-1")
        );
        assertTrue(ex.getMessage().contains("ProjectFileLeaseService dependency is required"));
        verify(taskRepository, never()).findByTaskIdAndUserForUpdate(any(), any());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldFailWhenDependencyMissingOnClaimWithoutCallingRowLockQuery() {
        User user = createUser();

        AgentTaskService noLeaseService = new AgentTaskService(
                taskRepository,
                actionRepository,
                null,
                (ProjectFileLeaseService) null
        );
        org.springframework.test.util.ReflectionTestUtils.setField(noLeaseService, "workspaceSessionService", workspaceSessionService);
        String sid = workspaceSessionService.createOrGetActiveSession(user.getId(), null).getSessionId();

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                noLeaseService.claimNextTask(user, "worker-1", 60, sid)
        );
        assertTrue(ex.getMessage().contains("ProjectFileLeaseService dependency is required"));
        verify(taskRepository, never()).findClaimableTasksForUpdate(any(), any(), any(), any(), any());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldPreventRowLockQueryWhenLockTimeoutFailsOnRelease() {
        User user = createUser();

        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lock timeout unavailable"))
                .when(projectFileLeaseService).trySetLockTimeout();

        assertThrows(ResponseStatusException.class, () ->
                taskService.releaseTask(user, "task-001", "worker-1")
        );

        verify(taskRepository, never()).findByTaskIdAndUserForUpdate(any(), any());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldPreventRowLockQueryWhenLockTimeoutFailsOnClaim() {
        User user = createUser();

        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lock timeout unavailable"))
                .when(projectFileLeaseService).trySetLockTimeout();
        String sid = workspaceSessionService.createOrGetActiveSession(user.getId(), null).getSessionId();

        assertThrows(ResponseStatusException.class, () ->
                taskService.claimNextTask(user, "worker-1", 60, sid)
        );

        verify(taskRepository, never()).findClaimableTasksForUpdate(any(), any(), any(), any(), any());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldFailClosedWhenDatabaseClockFails() {
        User user = createUser();
        AgentTask task = createTask(user, "running", "Active task");
        task.setProject(project);
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));

        when(projectFileLeaseService.getCurrentTime())
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PostgreSQL clock unavailable"));

        assertThrows(ResponseStatusException.class, () ->
                taskService.heartbeatTask(user, "task-001", "worker-1", 60)
        );
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    @Test
    void shouldLinkConversationAndPersistCompletedResearchResultIdempotently() {
        User user = createUser();
        ConversationRepository conversationRepository = mock(ConversationRepository.class);
        MessageRepository messageRepository = mock(MessageRepository.class);
        AgentTaskService convTaskService = new AgentTaskService(
                taskRepository,
                actionRepository,
                mock(ProjectRepository.class),
                projectFileLeaseService,
                conversationRepository,
                messageRepository
        );

        Conversation conv = new Conversation(42L, "Research Spring Boot REST", user.getEmail(), java.time.LocalDateTime.now());
        when(conversationRepository.save(any(Conversation.class))).thenReturn(conv);
        when(conversationRepository.findByIdAndUserEmail(42L, user.getEmail())).thenReturn(Optional.of(conv));
        when(taskRepository.findAllByUser_IdAndStatusInOrderByCreatedAtDesc(any(), any())).thenReturn(List.of());

        Map<String, Object> started = convTaskService.startTask(
                user,
                "Research official Spring Boot REST documentation",
                null,
                null,
                true
        );

        assertEquals(42L, started.get("conversation_id"));
        verify(messageRepository, times(1)).save(argThat(m -> "USER".equals(m.getRole())));

        AgentTask runningTask = createTask(user, "running", "Research official Spring Boot REST documentation");
        runningTask.setWorkerId("worker-1");
        runningTask.setLeaseExpiresAt(Instant.now().plusSeconds(60));
        runningTask.setCheckpointJson("{\"conversation_id\":42,\"final_answer\":\"Spring Boot 4 REST docs\",\"source_urls\":[\"https://docs.spring.io/spring-boot/\"]}");
        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L)).thenReturn(Optional.of(runningTask));
        when(actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc("task-001", 1L)).thenReturn(List.of());
        when(messageRepository.findByConversationIdOrderByCreatedAtAsc(42L)).thenReturn(List.of());

        Map<String, Object> finished = convTaskService.finishWorkerTask(user, "task-001", "worker-1", "completed");
        assertEquals("completed", finished.get("status"));
        verify(messageRepository, times(1)).save(argThat(m ->
                "AI".equals(m.getRole())
                        && m.getContent().contains("Spring Boot 4 REST docs")
                        && m.getContent().contains("https://docs.spring.io/spring-boot/")
        ));
    }

    @Test
    void shouldResumeNaturalCaptchaCheckpointPreserveTabAndHandleDuplicateAndTerminal() {
        User user = createUser();
        AgentTask task = createTask(user, "waiting_user", "Search Spring Boot docs");
        task.setWorkerId("expired-worker");
        task.setLeaseExpiresAt(Instant.now().minusSeconds(120));
        task.setCheckpointJson("{\"version\":1,\"current_step\":2,\"last_action\":\"human_intervention_required\",\"verification\":\"pending\",\"notes\":\"CAPTCHA detected on Google Search\",\"browser_tab_id\":456,\"current_url\":\"https://www.google.com/sorry\"}");

        when(taskRepository.findByTaskIdAndUserForUpdate("task-001", 1L))
                .thenReturn(Optional.of(task));
        when(taskRepository.findByTaskIdAndUser_Id("task-001", 1L))
                .thenReturn(Optional.of(task));
        when(actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc("task-001", 1L))
                .thenReturn(List.of());

        Map<String, Object> inspected = taskService.getTask(user, "task-001");
        @SuppressWarnings("unchecked")
        Map<String, Object> taskMap = (Map<String, Object>) inspected.get("task");
        assertEquals(Boolean.TRUE, taskMap.get("requires_captcha_confirmation"));

        Map<String, Object> resumed = taskService.resumeAfterCaptcha(user, "task-001");
        assertEquals(Boolean.TRUE, resumed.get("ok"));
        assertEquals("queued", resumed.get("status"));
        assertEquals("queued", task.getStatus());
        assertNull(task.getWorkerId());
        assertTrue(task.getCheckpointJson().contains("\"browser_tab_id\":456"));
        assertTrue(task.getCheckpointJson().contains("\"last_action\":\"captcha_user_confirmed\""));
        verify(actionRepository, times(1)).save(argThat(a ->
                "human_intervention".equals(a.getTool())
                        && "captcha_user_confirmed".equals(a.getAction())
                        && Boolean.TRUE.equals(a.isSuccessful())
        ));

        // Duplicate resume signal while already queued must be idempotent.
        Map<String, Object> duplicate = taskService.resumeAfterCaptcha(user, "task-001");
        assertEquals(Boolean.TRUE, duplicate.get("ok"));
        assertEquals(Boolean.TRUE, duplicate.get("duplicate_prevented"));

        // Terminal task cannot be resumed.
        task.setStatus("cancelled");
        Map<String, Object> terminal = taskService.resumeAfterCaptcha(user, "task-001");
        assertEquals(Boolean.FALSE, terminal.get("ok"));
        assertEquals("invalid_captcha_resume_state", terminal.get("status"));
    }
}
