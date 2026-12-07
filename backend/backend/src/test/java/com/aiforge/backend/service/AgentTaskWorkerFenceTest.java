
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentTaskWorkerFenceTest {

    private AgentTaskRepository taskRepository;
    private AgentTaskActionRepository actionRepository;
    private ProjectFileLeaseService projectFileLeaseService;
    private AgentTaskService taskService;
    private User user;

    private AgentTask createOwnedTask() {

        Instant now = Instant.now();

        AgentTask task = new AgentTask();

        task.setTaskId("task-fence-001");
        task.setUser(user);
        task.setGoal("Complete website setup");
        task.setStatus("running");

        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task.setCurrentStep(2);
        task.setCurrentStepDescription("Working");

        task.setWorkerId("worker-A");
        task.setHeartbeatAt(now);
        task.setLeaseExpiresAt(now.plusSeconds(60));

        return task;
    }

    private void mockOwnedTask(AgentTask task) {

        when(taskRepository.findByTaskIdAndUserForUpdate(
                "task-fence-001",
                1L
        )).thenReturn(Optional.of(task));
    }

    @BeforeEach
    void setUp() {

        taskRepository = mock(AgentTaskRepository.class);
        actionRepository = mock(AgentTaskActionRepository.class);
        projectFileLeaseService = mock(ProjectFileLeaseService.class);
        when(projectFileLeaseService.getCurrentTime()).thenAnswer(inv -> Instant.now());

        taskService = new AgentTaskService(
                taskRepository,
                actionRepository,
                null,
                projectFileLeaseService
        );

        user = new User();
        user.setId(1L);
    }

    @Test
    void shouldAllowCurrentWorkerToUpdateStep() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.setWorkerCurrentStep(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        3,
                        "Verify installation"
                );

        assertEquals(true, result.get("ok"));
        assertEquals(3, task.getCurrentStep());
        assertEquals("Verify installation",
                task.getCurrentStepDescription());

        verify(taskRepository).save(task);
    }

    @Test
    void shouldRejectStepUpdateFromAnotherWorker() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.setWorkerCurrentStep(
                        user,
                        task.getTaskId(),
                        "worker-B",
                        3,
                        "Verify installation"
                );

        assertEquals(false, result.get("ok"));
        assertEquals("lease_not_owned", result.get("status"));

        verify(taskRepository, never()).save(task);
    }

    @Test
    void shouldRejectStepRegression() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.setWorkerCurrentStep(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        1,
                        "Old step"
                );

        assertEquals(false, result.get("ok"));
        assertEquals("step_regression", result.get("status"));

        verify(taskRepository, never()).save(task);
    }

    @Test
    void shouldRecordActionWithoutIncrementingExecutionStep() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        when(actionRepository
                .findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
                        task.getTaskId(),
                        user.getId()
                )).thenReturn(List.of());

        Map<String, Object> result =
                taskService.recordWorkerAction(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        "browser",
                        "inspect_page",
                        Map.of("ok", true, "status", "inspected")
                );

        assertEquals(true, result.get("ok"));

        // One tool action must not advance the plan step.
        assertEquals(2, task.getCurrentStep());

        verify(actionRepository).save(any(AgentTaskAction.class));
        verify(taskRepository).save(task);
    }

    @Test
    void shouldRejectActionFromExpiredWorker() {

        AgentTask task = createOwnedTask();

        task.setLeaseExpiresAt(
                Instant.now().minusSeconds(5)
        );

        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.recordWorkerAction(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        "browser",
                        "click",
                        Map.of("ok", true)
                );

        assertEquals(false, result.get("ok"));
        assertEquals("lease_not_owned", result.get("status"));

        verify(actionRepository, never())
                .save(any(AgentTaskAction.class));
    }

    @Test
    void shouldBlockLegacyStepUpdateWhileWorkerOwnsTask() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.setCurrentStep(
                        user,
                        task.getTaskId(),
                        "Voice-side update"
                );

        assertEquals(false, result.get("ok"));
        assertEquals("worker_owns_task", result.get("status"));

        verify(taskRepository, never()).save(task);
    }

    @Test
    void shouldAllowUserPauseToReleaseWorkerLease() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.setStatus(
                        user,
                        task.getTaskId(),
                        "paused"
                );

        assertEquals(true, result.get("ok"));
        assertEquals("paused", task.getStatus());

        assertNull(task.getWorkerId());
        assertNull(task.getHeartbeatAt());
        assertNull(task.getLeaseExpiresAt());

        verify(taskRepository).save(task);
    }

    @Test
    void shouldAllowOnlyLeaseOwnerToCompleteTask() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.finishWorkerTask(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        "completed"
                );

        assertEquals(true, result.get("ok"));
        assertEquals("completed", task.getStatus());

        assertNull(task.getWorkerId());
        assertNull(task.getLeaseExpiresAt());

        verify(taskRepository).save(task);
    }

    @Test
    void shouldRejectCompletionFromAnotherWorker() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        Map<String, Object> result =
                taskService.finishWorkerTask(
                        user,
                        task.getTaskId(),
                        "worker-B",
                        "completed"
                );

        assertEquals(false, result.get("ok"));
        assertEquals("lease_not_owned", result.get("status"));

        assertEquals("running", task.getStatus());

        verify(taskRepository, never()).save(task);
    }


    @Test
    void shouldSynchronizeTaskStepWithSavedCheckpoint() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        String checkpoint =
                """
                {
                  "version": 1,
                  "current_step": 3
                }
                """;

        Map<String, Object> result =
                taskService.saveWorkerCheckpoint(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        checkpoint
                );

        assertEquals(true, result.get("ok"));
        assertEquals("checkpoint_saved", result.get("status"));

        assertEquals(3, task.getCurrentStep());
        assertEquals(checkpoint, task.getCheckpointJson());

        verify(taskRepository).save(task);
    }

    @Test
    void shouldRejectCheckpointStepRegression() {

        AgentTask task = createOwnedTask();
        mockOwnedTask(task);

        String checkpoint =
                """
                {
                  "version": 1,
                  "current_step": 1
                }
                """;

        Map<String, Object> result =
                taskService.saveWorkerCheckpoint(
                        user,
                        task.getTaskId(),
                        "worker-A",
                        checkpoint
                );

        assertEquals(false, result.get("ok"));
        assertEquals(
                "checkpoint_step_regression",
                result.get("status")
        );

        assertEquals(2, task.getCurrentStep());

        verify(taskRepository, never()).save(task);
    }

    @Test
    void shouldKeepCancellationTerminalFromWaitingUserAndRejectStaleWorker() {

        AgentTask task = createOwnedTask();
        task.setStatus("waiting_user");
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        mockOwnedTask(task);
        when(taskRepository.save(task)).thenReturn(task);

        Map<String, Object> cancelResult = taskService.finishTask(user, task.getTaskId(), "cancelled");
        assertEquals(true, cancelResult.get("ok"));
        assertEquals("cancelled", task.getStatus());

        Map<String, Object> staleHeartbeat = taskService.heartbeatTask(user, task.getTaskId(), "worker-A", 60);
        assertEquals(false, staleHeartbeat.get("ok"));
        assertEquals("task_not_running", staleHeartbeat.get("status"));

        Map<String, Object> staleCheckpoint = taskService.saveWorkerCheckpoint(
                user,
                task.getTaskId(),
                "worker-A",
                "{\"version\":1,\"current_step\":3}"
        );
        assertEquals(false, staleCheckpoint.get("ok"));
        assertEquals("lease_not_owned", staleCheckpoint.get("status"));
    }

    @Test
    void shouldRejectActionReconciliationAndCompletionOnCancelledTaskWithUnresolvedAction() {
        AgentTask task = createOwnedTask();
        task.setStatus("cancelled");
        task.setWorkerId(null);
        task.setHeartbeatAt(null);
        task.setLeaseExpiresAt(null);
        mockOwnedTask(task);

        Map<String, Object> reconcileAttempt = taskService.recordWorkerAction(
                user,
                task.getTaskId(),
                "worker-A",
                "guarded_batch",
                "apply",
                Map.of("ok", true, "status", "succeeded"),
                "idem-cancelled-1",
                "succeeded",
                "src/App.java"
        );
        assertEquals(false, reconcileAttempt.get("ok"));
        assertEquals("lease_not_owned", reconcileAttempt.get("status"));

        Map<String, Object> completeAttempt = taskService.finishWorkerTask(
                user,
                task.getTaskId(),
                "worker-A",
                "completed"
        );
        assertEquals(false, completeAttempt.get("ok"));
        assertEquals("lease_not_owned", completeAttempt.get("status"));
        assertEquals("cancelled", task.getStatus());
    }

}
