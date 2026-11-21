
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentTaskWorkerLeaseTest {

    private AgentTaskRepository taskRepository;
    private AgentTaskActionRepository actionRepository;
    private AgentTaskService taskService;

    private User user;

    @BeforeEach
    void setUp() {

        taskRepository = mock(AgentTaskRepository.class);
        actionRepository = mock(AgentTaskActionRepository.class);

        taskService = new AgentTaskService(
                taskRepository,
                actionRepository
        );

        user = new User();
        user.setId(1L);
    }

    private AgentTask createRunningTask() {

        Instant now = Instant.now();

        AgentTask task = new AgentTask();

        task.setTaskId("task-lease-001");
        task.setUser(user);
        task.setGoal("Complete website setup");
        task.setStatus("running");
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task.setCurrentStep(2);
        task.setCurrentStepDescription("Setup in progress");

        return task;
    }

    private void mockClaimableTask(AgentTask task) {

        when(taskRepository.findClaimableTasksForUpdate(
                eq(1L),
                eq(List.of("queued", "running")),
                any(Instant.class),
                eq("worker-A"),
                any(Pageable.class)
        )).thenReturn(List.of(task));
    }

    // ========================================
    // TEST 1: CLAIM UNOWNED TASK
    // ========================================

    @Test
    void shouldClaimUnownedRunningTask() {

        AgentTask task = createRunningTask();

        mockClaimableTask(task);

        Map<String, Object> result =
                taskService.claimNextTask(
                        user,
                        "worker-A",
                        60
                );

        assertEquals(true, result.get("ok"));
        assertEquals("claimed", result.get("status"));

        assertEquals("worker-A", task.getWorkerId());
        assertNotNull(task.getHeartbeatAt());
        assertNotNull(task.getLeaseExpiresAt());
        assertTrue(task.getLeaseExpiresAt().isAfter(Instant.now()));

        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 2: NO TASK AVAILABLE
    // ========================================

    @Test
    void shouldReturnNoTaskWhenNothingIsClaimable() {

        when(taskRepository.findClaimableTasksForUpdate(
                eq(1L),
                eq(List.of("queued", "running")),
                any(Instant.class),
                eq("worker-A"),
                any(Pageable.class)
        )).thenReturn(List.of());

        Map<String, Object> result =
                taskService.claimNextTask(
                        user,
                        "worker-A",
                        60
                );

        assertEquals(true, result.get("ok"));
        assertEquals("no_task", result.get("status"));

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 3: RENEW OWN LEASE
    // ========================================

    @Test
    void shouldRenewExistingWorkerLease() {

        AgentTask task = createRunningTask();

        task.setWorkerId("worker-A");
        task.setHeartbeatAt(Instant.now());
        task.setLeaseExpiresAt(
                Instant.now().plusSeconds(20)
        );

        mockClaimableTask(task);

        Map<String, Object> result =
                taskService.claimNextTask(
                        user,
                        "worker-A",
                        60
                );

        assertEquals(true, result.get("ok"));
        assertEquals("lease_renewed", result.get("status"));

        assertTrue(
                task.getLeaseExpiresAt().isAfter(
                        Instant.now().plusSeconds(40)
                )
        );

        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 4: REJECT FOREIGN WORKER HEARTBEAT
    // ========================================

    @Test
    void shouldRejectHeartbeatFromAnotherWorker() {

        AgentTask task = createRunningTask();

        task.setWorkerId("worker-A");
        task.setLeaseExpiresAt(
                Instant.now().plusSeconds(60)
        );

        when(taskRepository.findByTaskIdAndUserForUpdate(
                "task-lease-001",
                1L
        )).thenReturn(java.util.Optional.of(task));

        Map<String, Object> result =
                taskService.heartbeatTask(
                        user,
                        "task-lease-001",
                        "worker-B",
                        60
                );

        assertEquals(false, result.get("ok"));
        assertEquals("lease_not_owned", result.get("status"));

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 5: REJECT EXPIRED LEASE HEARTBEAT
    // ========================================

    @Test
    void shouldRejectHeartbeatAfterLeaseExpires() {

        AgentTask task = createRunningTask();

        task.setWorkerId("worker-A");
        task.setLeaseExpiresAt(
                Instant.now().minusSeconds(5)
        );

        when(taskRepository.findByTaskIdAndUserForUpdate(
                "task-lease-001",
                1L
        )).thenReturn(java.util.Optional.of(task));

        Map<String, Object> result =
                taskService.heartbeatTask(
                        user,
                        "task-lease-001",
                        "worker-A",
                        60
                );

        assertEquals(false, result.get("ok"));
        assertEquals("lease_expired", result.get("status"));

        verify(taskRepository, never())
                .save(any(AgentTask.class));
    }

    // ========================================
    // TEST 6: RELEASE OWN LEASE
    // ========================================

    @Test
    void shouldReleaseOwnedLease() {

        AgentTask task = createRunningTask();

        task.setWorkerId("worker-A");
        task.setHeartbeatAt(Instant.now());
        task.setLeaseExpiresAt(
                Instant.now().plusSeconds(60)
        );

        when(taskRepository.findByTaskIdAndUserForUpdate(
                "task-lease-001",
                1L
        )).thenReturn(java.util.Optional.of(task));

        Map<String, Object> result =
                taskService.releaseTask(
                        user,
                        "task-lease-001",
                        "worker-A"
                );

        assertEquals(true, result.get("ok"));
        assertEquals("lease_released", result.get("status"));

        assertNull(task.getWorkerId());
        assertNull(task.getHeartbeatAt());
        assertNull(task.getLeaseExpiresAt());

        // Releasing ownership does not complete the task.
        assertEquals("running", task.getStatus());

        verify(taskRepository).save(task);
    }
}
