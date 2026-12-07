
package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentTaskWorkerLeaseTest {

    private AgentTaskRepository taskRepository;
    private AgentTaskActionRepository actionRepository;
    private ProjectFileLeaseService projectFileLeaseService;
    private AgentTaskService taskService;

    private User user;
    private Project project;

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

        project = new Project();
        project.setId(42L);

        WorkspaceSessionService ws = new WorkspaceSessionService();
        org.springframework.test.util.ReflectionTestUtils.setField(taskService, "workspaceSessionService", ws);
        sessionId = ws.createOrGetActiveSession(user.getId(), null).getSessionId();
        ws.authorizeTask(user.getId(), sessionId, "task-lease-001");
    }

    private String sessionId;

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
                        60,
                        sessionId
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
                        60,
                        sessionId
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
                        60,
                        sessionId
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

    // ========================================
    // TEST 7: EXPIRED OLD WORKER CLEANUP ON REASSIGNMENT
    // ========================================

    @Test
    void shouldCleanExpiredWorkerLeasesOnReassignment() {
        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-old");
        task.setLeaseExpiresAt(Instant.now().minusSeconds(10));

        mockClaimableTask(task);

        Map<String, Object> result = taskService.claimNextTask(user, "worker-A", 60, sessionId);

        assertEquals(true, result.get("ok"));
        assertEquals("claimed", result.get("status"));
        assertEquals("worker-A", task.getWorkerId());

        // File lease cleanup must have been invoked for this task and project
        verify(projectFileLeaseService).releaseHeldTaskLeases(42L, "task-lease-001");
        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 8: SAME-WORKER VALID LEASE NOT CLEANED
    // ========================================

    @Test
    void shouldNotCleanLeasesOnSameWorkerValidRenewal() {
        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-A");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        mockClaimableTask(task);

        Map<String, Object> result = taskService.claimNextTask(user, "worker-A", 60, sessionId);

        assertEquals(true, result.get("ok"));
        assertEquals("lease_renewed", result.get("status"));

        // File lease cleanup must NEVER be called when same worker renews valid lease
        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 9: TASK RENEWED WHILE CLAIM QUERY WAITS IS NOT REASSIGNED
    // ========================================

    @Test
    void shouldNotReassignTaskIfRenewedWhileWaitingForRowLock() {
        Instant t0 = Instant.parse("2026-11-21T10:00:00Z");
        Instant t1 = Instant.parse("2026-11-21T10:00:05Z");

        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-other");
        // While waiting for row lock, worker-other renewed lease to t1 + 60s
        task.setLeaseExpiresAt(t1.plusSeconds(60));

        // First call to getCurrentTime returns t0 (before lock)
        // Second call to getCurrentTime returns t1 (after lock)
        when(projectFileLeaseService.getCurrentTime()).thenReturn(t0, t1);

        when(taskRepository.findClaimableTasksForUpdate(
                eq(1L),
                eq(List.of("queued", "running")),
                eq(t0),
                eq("worker-A"),
                any(Pageable.class)
        )).thenReturn(List.of(task));

        Map<String, Object> result = taskService.claimNextTask(user, "worker-A", 60, sessionId);

        assertEquals(true, result.get("ok"));
        assertEquals("no_task", result.get("status"));

        // Must NOT reassign, clean leases, or save
        assertEquals("worker-other", task.getWorkerId());
        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    // ========================================
    // TEST 10: FAIL CLOSED ON SET LOCK TIMEOUT FAILURE
    // ========================================

    @Test
    void shouldFailClosedIfLockTimeoutSetupFails() {
        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lock timeout unavailable"))
                .when(projectFileLeaseService).trySetLockTimeout();

        assertThrows(ResponseStatusException.class, () ->
                taskService.claimNextTask(user, "worker-A", 60, sessionId)
        );

        verify(taskRepository, never()).findClaimableTasksForUpdate(any(), any(), any(), any(), any());
    }

    // ========================================
    // TEST 11: FAIL CLOSED ON DATABASE CLOCK FAILURE
    // ========================================

    @Test
    void shouldFailClosedIfDatabaseClockFails() {
        when(projectFileLeaseService.getCurrentTime())
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PostgreSQL clock unavailable"));

        assertThrows(ResponseStatusException.class, () ->
                taskService.claimNextTask(user, "worker-A", 60, sessionId)
        );

        verify(taskRepository, never()).findClaimableTasksForUpdate(any(), any(), any(), any(), any());
    }

    // ========================================
    // TEST 12: CLEANUP EXCEPTION ABORTS REASSIGNMENT
    // ========================================

    @Test
    void shouldAbortReassignmentIfCleanupFails() {
        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-old");
        task.setLeaseExpiresAt(Instant.now().minusSeconds(10));

        mockClaimableTask(task);

        when(projectFileLeaseService.releaseHeldTaskLeases(42L, "task-lease-001"))
                .thenThrow(new RuntimeException("Simulated cleanup failure"));

        assertThrows(RuntimeException.class, () ->
                taskService.claimNextTask(user, "worker-A", 60, sessionId)
        );

        // Reassignment must have been aborted
        assertEquals("worker-old", task.getWorkerId());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    // ========================================
    // TEST 13: RELEASE TASK CLEANUP
    // ========================================

    @Test
    void shouldCleanHeldLeasesOnReleaseTask() {
        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-A");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-lease-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.releaseTask(user, "task-lease-001", "worker-A");

        assertEquals(true, result.get("ok"));
        assertEquals("lease_released", result.get("status"));
        assertNull(task.getWorkerId());

        verify(projectFileLeaseService).releaseHeldTaskLeases(42L, "task-lease-001");
        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 14: ABORT RELEASE TASK IF CLEANUP FAILS
    // ========================================

    @Test
    void shouldAbortReleaseTaskIfCleanupFails() {
        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-A");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-lease-001", 1L))
                .thenReturn(Optional.of(task));

        when(projectFileLeaseService.releaseHeldTaskLeases(42L, "task-lease-001"))
                .thenThrow(new RuntimeException("Simulated cleanup failure"));

        assertThrows(RuntimeException.class, () ->
                taskService.releaseTask(user, "task-lease-001", "worker-A")
        );

        assertEquals("worker-A", task.getWorkerId());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    // ========================================
    // TEST 15: ORDINARY HEARTBEAT DOES NOT TRIGGER CLEANUP
    // ========================================

    @Test
    void shouldNotTriggerCleanupDuringHeartbeat() {
        AgentTask task = createRunningTask();
        task.setProject(project);
        task.setWorkerId("worker-A");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        when(taskRepository.findByTaskIdAndUserForUpdate("task-lease-001", 1L))
                .thenReturn(Optional.of(task));

        Map<String, Object> result = taskService.heartbeatTask(user, "task-lease-001", "worker-A", 60);

        assertEquals(true, result.get("ok"));
        assertEquals("lease_renewed", result.get("status"));

        verify(projectFileLeaseService, never()).releaseHeldTaskLeases(anyLong(), anyString());
        verify(taskRepository).save(task);
    }

    // ========================================
    // TEST 16: FAIL CLOSED ON CLAIM IF LEASE SERVICE MISSING
    // ========================================

    @Test
    void shouldFailClaimNextTaskWhenLeaseServiceIsMissing() {
        AgentTaskService noLeaseService = new AgentTaskService(
                taskRepository,
                actionRepository,
                null,
                (ProjectFileLeaseService) null
        );
        WorkspaceSessionService ws = new WorkspaceSessionService();
        org.springframework.test.util.ReflectionTestUtils.setField(noLeaseService, "workspaceSessionService", ws);
        String localSid = ws.createOrGetActiveSession(user.getId(), null).getSessionId();

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                noLeaseService.claimNextTask(user, "worker-A", 60, localSid)
        );
        assertTrue(ex.getMessage().contains("ProjectFileLeaseService dependency is required"));
        verify(taskRepository, never()).findClaimableTasksForUpdate(any(), any(), any(), any(), any());
    }

    // ========================================
    // TEST 17: FAIL CLOSED ON RELEASE IF LEASE SERVICE MISSING
    // ========================================

    @Test
    void shouldFailReleaseTaskWhenLeaseServiceIsMissingWithoutRowLockQuery() {
        AgentTaskService noLeaseService = new AgentTaskService(
                taskRepository,
                actionRepository,
                null,
                (ProjectFileLeaseService) null
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                noLeaseService.releaseTask(user, "task-lease-001", "worker-A")
        );
        assertTrue(ex.getMessage().contains("ProjectFileLeaseService dependency is required"));
        verify(taskRepository, never()).findByTaskIdAndUserForUpdate(any(), any());
        verify(taskRepository, never()).save(any(AgentTask.class));
    }

    // ========================================
    // TEST 18: FAIL CLOSED ON RELEASE IF LOCK TIMEOUT SETUP FAILS
    // ========================================

    @Test
    void shouldFailClosedIfLockTimeoutSetupFailsOnRelease() {
        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lock timeout unavailable"))
                .when(projectFileLeaseService).trySetLockTimeout();

        assertThrows(ResponseStatusException.class, () ->
                taskService.releaseTask(user, "task-lease-001", "worker-A")
        );

        verify(taskRepository, never()).findByTaskIdAndUserForUpdate(any(), any());
    }
}
