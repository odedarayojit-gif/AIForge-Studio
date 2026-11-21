
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collection;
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
    private AgentTaskService taskService;

    @BeforeEach
    void setUp() {

        taskRepository = mock(AgentTaskRepository.class);
        actionRepository = mock(AgentTaskActionRepository.class);

        taskService = new AgentTaskService(
                taskRepository,
                actionRepository
        );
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

}
