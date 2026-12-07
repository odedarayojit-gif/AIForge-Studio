package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 48F: Real PostgreSQL (disposable Testcontainers) concurrent task-claim,
 * lease-reclamation, stale-worker fencing, and lock-timeout integration tests.
 */
@SpringBootTest
class AgentTaskConcurrentClaimPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("agent_task_concurrent_claim", true);

    @DynamicPropertySource
    static void configureIsolatedDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", ISOLATED_DB::getJdbcUrl);
        registry.add("spring.datasource.username", ISOLATED_DB::getUsername);
        registry.add("spring.datasource.password", ISOLATED_DB::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void tearDownIsolatedDatabase() {
        ISOLATED_DB.close();
    }

    @Autowired
    private AgentTaskService agentTaskService;

    @Autowired
    private AgentTaskRepository taskRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private WorkspaceSessionService workspaceSessionService;

    private User testUser;
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        String jdbcUrl = ISOLATED_DB.getJdbcUrl();
        assertFalse(jdbcUrl.contains("aiforge_vector"), "Must never target production database");
        assertFalse(jdbcUrl.contains(":5433"), "Must never target production port 5433");

        DatabaseMigrationRunner.runMigrations(dataSource);
        taskRepository.deleteAll();

        testUser = userRepository.findByEmail("concurrent_claim_tester@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Concurrent Claim Tester");
            u.setEmail("concurrent_claim_tester@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        sessionId = workspaceSessionService.createOrGetActiveSession(testUser.getId(), null).getSessionId();
    }

    private AgentTask createQueuedTask(String taskId, Instant createdAt) {
        AgentTask task = new AgentTask();
        task.setTaskId(taskId);
        task.setUser(testUser);
        task.setGoal("Concurrent claim test " + taskId);
        task.setStatus("queued");
        task.setCurrentStep(0);
        task.setCreatedAt(createdAt);
        task.setUpdatedAt(createdAt);
        AgentTask saved = taskRepository.save(task);
        workspaceSessionService.authorizeTask(testUser.getId(), sessionId, taskId);
        return saved;
    }

    @Test
    void threeConcurrentSlotsClaimThreeDistinctTasksWithoutOverlap() throws Exception {
        Instant base = Instant.now().minusSeconds(10);
        createQueuedTask("pg-claim-t1", base);
        createQueuedTask("pg-claim-t2", base.plusMillis(10));
        createQueuedTask("pg-claim-t3", base.plusMillis(20));

        CyclicBarrier barrier = new CyclicBarrier(3);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                final String workerId = "pg-slot-" + i;
                futures.add(pool.submit((Callable<Map<String, Object>>) () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return agentTaskService.claimNextTask(testUser, workerId, 60, sessionId);
                }));
            }

            Set<String> claimedTaskIds = new HashSet<>();
            Set<String> claimedWorkers = new HashSet<>();
            for (Future<Map<String, Object>> future : futures) {
                Map<String, Object> res = future.get(20, TimeUnit.SECONDS);
                assertEquals(true, res.get("ok"));
                assertEquals("claimed", res.get("status"));
                @SuppressWarnings("unchecked")
                Map<String, Object> taskMap = (Map<String, Object>) res.get("task");
                assertNotNull(taskMap);
                claimedTaskIds.add((String) taskMap.get("task_id"));
                claimedWorkers.add((String) taskMap.get("worker_id"));
            }

            assertEquals(Set.of("pg-claim-t1", "pg-claim-t2", "pg-claim-t3"), claimedTaskIds);
            assertEquals(Set.of("pg-slot-1", "pg-slot-2", "pg-slot-3"), claimedWorkers);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void singleQueuedTaskCanOnlyBeClaimedByOneOfThreeSimultaneousWorkers() throws Exception {
        createQueuedTask("pg-single-t1", Instant.now().minusSeconds(5));

        CyclicBarrier barrier = new CyclicBarrier(3);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                final String workerId = "pg-race-slot-" + i;
                futures.add(pool.submit((Callable<Map<String, Object>>) () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return agentTaskService.claimNextTask(testUser, workerId, 60, sessionId);
                }));
            }

            int claimedCount = 0;
            int noTaskCount = 0;
            String winner = null;
            for (Future<Map<String, Object>> future : futures) {
                Map<String, Object> res = future.get(20, TimeUnit.SECONDS);
                assertEquals(true, res.get("ok"));
                if ("claimed".equals(res.get("status"))) {
                    claimedCount++;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> taskMap = (Map<String, Object>) res.get("task");
                    winner = (String) taskMap.get("worker_id");
                } else if ("no_task".equals(res.get("status"))) {
                    noTaskCount++;
                } else {
                    fail("Unexpected claim status: " + res.get("status"));
                }
            }

            assertEquals(1, claimedCount);
            assertEquals(2, noTaskCount);
            AgentTask persisted = taskRepository.findByTaskIdAndUser_Id("pg-single-t1", testUser.getId()).orElseThrow();
            assertEquals("running", persisted.getStatus());
            assertEquals(winner, persisted.getWorkerId());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredLeaseIsReclaimedAndOldWorkerIsFencedOut() {
        Instant past = Instant.now().minusSeconds(60);
        AgentTask task = new AgentTask();
        task.setTaskId("pg-expired-t1");
        task.setUser(testUser);
        task.setGoal("Expired lease task");
        task.setStatus("running");
        task.setCurrentStep(1);
        task.setWorkerId("old-worker");
        task.setHeartbeatAt(past.minusSeconds(30));
        task.setLeaseExpiresAt(past);
        task.setCreatedAt(past.minusSeconds(60));
        task.setUpdatedAt(past);
        taskRepository.save(task);
        workspaceSessionService.authorizeTask(testUser.getId(), sessionId, "pg-expired-t1");

        Map<String, Object> claim = agentTaskService.claimNextTask(testUser, "new-worker", 60, sessionId);
        assertEquals(true, claim.get("ok"));
        assertEquals("claimed", claim.get("status"));

        Map<String, Object> oldHeartbeat = agentTaskService.heartbeatTask(testUser, "pg-expired-t1", "old-worker", 60);
        assertEquals(false, oldHeartbeat.get("ok"));
        assertEquals("lease_not_owned", oldHeartbeat.get("status"));

        Map<String, Object> oldStep = agentTaskService.setWorkerCurrentStep(testUser, "pg-expired-t1", "old-worker", 2, "Stale step");
        assertEquals(false, oldStep.get("ok"));
        assertEquals("lease_not_owned", oldStep.get("status"));

        Map<String, Object> oldCkpt = agentTaskService.saveWorkerCheckpoint(
                testUser, "pg-expired-t1", "old-worker", "{\"version\":1,\"current_step\":2}"
        );
        assertEquals(false, oldCkpt.get("ok"));
        assertEquals("lease_not_owned", oldCkpt.get("status"));

        Map<String, Object> oldFinish = agentTaskService.finishWorkerTask(testUser, "pg-expired-t1", "old-worker", "completed");
        assertEquals(false, oldFinish.get("ok"));
        assertEquals("lease_not_owned", oldFinish.get("status"));
    }

    @Test
    void lockTimeoutAbortsContendedClaimWithoutCorruptingQueuedTask() throws Exception {
        createQueuedTask("pg-lock-t1", Instant.now().minusSeconds(5));

        try (Connection lockConn = dataSource.getConnection()) {
            lockConn.setAutoCommit(false);
            try (PreparedStatement ps = lockConn.prepareStatement(
                    "SELECT task_id FROM agent_tasks WHERE task_id = ? FOR UPDATE"
            )) {
                ps.setString(1, "pg-lock-t1");
                ps.executeQuery();
            }

            assertThrows(Exception.class, () -> agentTaskService.claimNextTask(testUser, "blocked-worker", 60, sessionId));

            // Roll back the outer row lock; task must remain queued & unowned, then claim cleanly
            lockConn.rollback();
        }

        AgentTask stillQueued = taskRepository.findByTaskIdAndUser_Id("pg-lock-t1", testUser.getId()).orElseThrow();
        assertEquals("queued", stillQueued.getStatus());
        assertNull(stillQueued.getWorkerId());

        Map<String, Object> recoveredClaim = agentTaskService.claimNextTask(testUser, "recovered-worker", 60, sessionId);
        assertEquals(true, recoveredClaim.get("ok"));
        assertEquals("claimed", recoveredClaim.get("status"));
    }
}
