package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres-it")
class AgentTaskActionConcurrencyIT {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres")
    )
            .withDatabaseName("aiforge_it")
            .withUsername("aiforge_it")
            .withPassword("aiforge_it");

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired
    private AgentTaskService agentTaskService;

    @Autowired
    private AgentTaskRepository taskRepository;

    @Autowired
    private AgentTaskActionRepository actionRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private WorkspaceSessionService workspaceSessionService;

    private TransactionTemplate txTemplate;
    private User owner;
    private String taskId;
    private String sessionId;

    @BeforeEach
    void setUp() {
        txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setName("IT Worker Owner");
        user.setEmail("it-owner-" + suffix + "@example.com");
        user.setPassword("unused-password-hash");
        user.setRole(Role.USER);
        owner = userRepository.saveAndFlush(user);

        Map<String, Object> started = agentTaskService.startTask(owner, "Concurrency test goal " + suffix);
        assertEquals(true, started.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> taskMap = (Map<String, Object>) started.get("task");
        taskId = String.valueOf(taskMap.get("task_id"));
        sessionId = workspaceSessionService.createOrGetActiveSession(owner.getId(), null).getSessionId();
        workspaceSessionService.authorizeTask(owner.getId(), sessionId, taskId);

        Map<String, Object> claimed = agentTaskService.claimNextTask(owner, "worker-1", 60, sessionId);
        assertEquals(true, claimed.get("ok"));
        assertEquals("claimed", claimed.get("status"));
    }

    @AfterEach
    void tearDown() {
        if (taskId != null) {
            jdbcTemplate.update("DELETE FROM agent_task_actions WHERE task_id = ?", taskId);
            jdbcTemplate.update("DELETE FROM agent_tasks WHERE task_id = ?", taskId);
        }
        if (owner != null && owner.getId() != null) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", owner.getId());
        }
    }

    private <T> List<T> runConcurrently(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<T> wrapFirst = () -> {
                ready.countDown();
                assertTrue(go.await(5, TimeUnit.SECONDS));
                return first.call();
            };
            Callable<T> wrapSecond = () -> {
                ready.countDown();
                assertTrue(go.await(5, TimeUnit.SECONDS));
                return second.call();
            };
            Future<T> f1 = pool.submit(wrapFirst);
            Future<T> f2 = pool.submit(wrapSecond);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            return List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void concurrentDuplicateStartedProducesSingleRowAndIdempotentReplay() throws Exception {
        List<Map<String, Object>> results = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("status", "started"),
                        "key-dup-start", "started", "#submit"
                ),
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("status", "started"),
                        "key-dup-start", "started", "#submit"
                )
        );

        long recorded = results.stream().filter(r -> "action_recorded".equals(r.get("status"))).count();
        long replayed = results.stream().filter(r -> "action_intent_exists".equals(r.get("status"))
                && Boolean.TRUE.equals(r.get("idempotent_replay"))).count();
        assertEquals(1, recorded);
        assertEquals(1, replayed);

        List<AgentTaskAction> rows = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(taskId, owner.getId());
        assertEquals(1, rows.size());
        assertEquals("started", rows.get(0).getExecutionState());
    }

    @Test
    void concurrentConflictingPayloadOnSameKeyReturnsIdempotencyConflict() throws Exception {
        List<Map<String, Object>> results = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("status", "started"),
                        "key-conflict", "started", "#btn-a"
                ),
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "read_file", "collect_context", Map.of("status", "started"),
                        "key-conflict", "started", "Alice"
                )
        );

        long recorded = results.stream().filter(r -> "action_recorded".equals(r.get("status"))).count();
        long conflicts = results.stream().filter(r -> "idempotency_conflict".equals(r.get("status"))
                && Boolean.FALSE.equals(r.get("ok"))).count();
        assertEquals(1, recorded);
        assertEquals(1, conflicts);

        List<AgentTaskAction> rows = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(taskId, owner.getId());
        assertEquals(1, rows.size());
    }

    @Test
    void concurrentTerminalFinalizationEnforcesImmutabilityAndIdempotentReplay() throws Exception {
        Map<String, Object> start1 = agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "screen_read", "read_page_content", Map.of("status", "started"),
                "key-race-1", "started", "#btn-1"
        );
        assertEquals(true, start1.get("ok"));

        List<Map<String, Object>> conflictRace = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("ok", true, "status", "clicked"),
                        "key-race-1", "succeeded", "#btn-1"
                ),
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("ok", false, "status", "element_not_found"),
                        "key-race-1", "failed", "#btn-1"
                )
        );

        long updated = conflictRace.stream().filter(r -> "action_updated".equals(r.get("status"))).count();
        long immutable = conflictRace.stream().filter(r -> "action_state_immutable".equals(r.get("status"))
                && Boolean.FALSE.equals(r.get("ok"))).count();
        assertEquals(1, updated);
        assertEquals(1, immutable);

        AgentTaskAction raced = actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, "key-race-1").orElseThrow();
        assertTrue(List.of("succeeded", "failed").contains(raced.getExecutionState()));

        Map<String, Object> start2 = agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "screen_read", "read_page_content", Map.of("status", "started"),
                "key-race-2", "started", "#btn-2"
        );
        assertEquals(true, start2.get("ok"));

        List<Map<String, Object>> dupRace = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("ok", true, "status", "clicked"),
                        "key-race-2", "succeeded", "#btn-2"
                ),
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("ok", true, "status", "clicked"),
                        "key-race-2", "succeeded", "#btn-2"
                )
        );

        long dupUpdated = dupRace.stream().filter(r -> "action_updated".equals(r.get("status"))).count();
        long dupReplay = dupRace.stream().filter(r -> "action_intent_exists".equals(r.get("status"))
                && Boolean.TRUE.equals(r.get("idempotent_replay"))).count();
        assertEquals(1, dupUpdated);
        assertEquals(1, dupReplay);

        AgentTaskAction raced2 = actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, "key-race-2").orElseThrow();
        assertEquals("succeeded", raced2.getExecutionState());
    }

    @Test
    void leaseExpiryAndTakeoverRejectsStaleWorkerFinalization() throws Exception {
        Map<String, Object> started = agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "read_file", "collect_context", Map.of("status", "started"),
                "key-takeover", "started", "Alice"
        );
        assertEquals(true, started.get("ok"));

        // Expire worker-1's lease in PostgreSQL so worker-2 can claim the task.
        txTemplate.executeWithoutResult(status -> {
            AgentTask t = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
            t.setLeaseExpiresAt(Instant.now().minusSeconds(30));
            taskRepository.saveAndFlush(t);
        });

        List<Map<String, Object>> results = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "read_file", "collect_context", Map.of("ok", true, "status", "sent"),
                        "key-takeover", "succeeded", "Alice"
                ),
                () -> agentTaskService.claimNextTask(owner, "worker-2", 60, sessionId)
        );

        Map<String, Object> staleFinalize = results.get(0);
        Map<String, Object> claimResult = results.get(1);

        assertEquals(false, staleFinalize.get("ok"));
        assertEquals("lease_not_owned", staleFinalize.get("status"));
        assertEquals(true, claimResult.get("ok"));
        assertEquals("claimed", claimResult.get("status"));

        AgentTaskAction action = actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, "key-takeover").orElseThrow();
        assertEquals("started", action.getExecutionState());
        AgentTask updatedTask = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
        assertEquals("worker-2", updatedTask.getWorkerId());
    }

    @Test
    void partialUniqueIndexEnforcesUniqueNonNullKeysAndAllowsNullKeys() {
        String indexDef = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE tablename = 'agent_task_actions' AND indexname = 'ux_agent_task_actions_task_idempotency_key'",
                String.class
        );
        assertNotNull(indexDef);
        assertTrue(indexDef.contains("CREATE UNIQUE INDEX ux_agent_task_actions_task_idempotency_key"));
        assertTrue(indexDef.contains("(task_id, idempotency_key)"));
        assertTrue(indexDef.contains("WHERE (idempotency_key IS NOT NULL)"));

        jdbcTemplate.update(
                "INSERT INTO agent_task_actions (task_id, attempt, step_number, completed, tool_name, action_name, successful, result_status, idempotency_key, execution_state, created_at) "
                        + "VALUES (?, 1, 1, false, 't', 'a', false, 'started', 'dup-key', 'started', now())",
                taskId
        );

        assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update(
                "INSERT INTO agent_task_actions (task_id, attempt, step_number, completed, tool_name, action_name, successful, result_status, idempotency_key, execution_state, created_at) "
                        + "VALUES (?, 2, 1, false, 't', 'a', false, 'started', 'dup-key', 'started', now())",
                taskId
        ));

        jdbcTemplate.update(
                "INSERT INTO agent_task_actions (task_id, attempt, step_number, completed, tool_name, action_name, successful, result_status, idempotency_key, execution_state, created_at) "
                        + "VALUES (?, 3, 1, true, 'observe_desktop_screen', 'observe', true, 'ok', NULL, 'succeeded', now())",
                taskId
        );
        jdbcTemplate.update(
                "INSERT INTO agent_task_actions (task_id, attempt, step_number, completed, tool_name, action_name, successful, result_status, idempotency_key, execution_state, created_at) "
                        + "VALUES (?, 4, 1, true, 'observe_desktop_screen', 'observe', true, 'ok', NULL, 'succeeded', now())",
                taskId
        );

        Integer nullCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM agent_task_actions WHERE task_id = ? AND idempotency_key IS NULL",
                Integer.class,
                taskId
        );
        assertEquals(2, nullCount);
    }

    @Test
    void primaryTaskRowLockUsesBoundedLockTimeout() throws Exception {
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            Future<?> holdFuture = holder.submit(() -> txTemplate.executeWithoutResult(status -> {
                actionRepository.findByTaskIdAndUserForUpdate(taskId, owner.getId()).orElseThrow();
                lockHeld.countDown();
                try {
                    assertTrue(releaseLock.await(15, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }));

            assertTrue(lockHeld.await(5, TimeUnit.SECONDS));
            assertThrows(DataAccessException.class, () -> agentTaskService.recordWorkerAction(
                    owner, taskId, "worker-1",
                    "screen_read", "read_page_content", Map.of("status", "started"),
                    "key-lock-timeout", "started", "#btn"
            ));
            releaseLock.countDown();
            holdFuture.get(10, TimeUnit.SECONDS);
            assertTrue(actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, "key-lock-timeout").isEmpty());
        } finally {
            releaseLock.countDown();
            holder.shutdownNow();
            holder.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void finishWorkerTaskCompletedBlockedWhenUnresolvedActionExistsAndAllowedAfterReconcile() {
        agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "read_file", "collect_context", Map.of("status", "started"),
                "key-finish-guard", "started", "Alice"
        );

        Map<String, Object> blocked = agentTaskService.finishWorkerTask(owner, taskId, "worker-1", "completed");
        assertEquals(false, blocked.get("ok"));
        assertEquals("unresolved_action_pending", blocked.get("status"));

        AgentTask stillRunning = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
        assertEquals("running", stillRunning.getStatus());
        assertEquals("worker-1", stillRunning.getWorkerId());

        agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "read_file", "collect_context", Map.of("ok", true, "status", "confirmed"),
                "key-finish-guard", "succeeded", "Alice"
        );

        Map<String, Object> completed = agentTaskService.finishWorkerTask(owner, taskId, "worker-1", "completed");
        assertEquals(true, completed.get("ok"));
        assertEquals("completed", completed.get("status"));

        AgentTask finished = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
        assertEquals("completed", finished.getStatus());
        assertNull(finished.getWorkerId());
    }

    @Test
    void concurrentRecordActionAndFinishCompletedCannotRacePastCompletionGuard() throws Exception {
        List<Map<String, Object>> results = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("status", "started"),
                        "key-race-complete", "started", "#submit"
                ),
                () -> agentTaskService.finishWorkerTask(owner, taskId, "worker-1", "completed")
        );

        Map<String, Object> actionRes = results.get(0);
        Map<String, Object> finishRes = results.get(1);

        AgentTask finalTask = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
        List<AgentTaskAction> actions = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(taskId, owner.getId());

        if (Boolean.TRUE.equals(finishRes.get("ok"))) {
            assertEquals("completed", finalTask.getStatus());
            assertEquals(false, actionRes.get("ok"));
            assertEquals("lease_not_owned", actionRes.get("status"));
            assertTrue(actions.isEmpty());
        } else {
            assertEquals("unresolved_action_pending", finishRes.get("status"));
            assertEquals("running", finalTask.getStatus());
            assertEquals(true, actionRes.get("ok"));
            assertEquals(1, actions.size());
            assertEquals("started", actions.get(0).getExecutionState());
        }
    }

    @Test
    void concurrentRecordActionAndNormalFinishCompletedCannotRacePastCompletionGuard() throws Exception {
        // Expire worker-1's lease so normal finishTask(completed) is eligible if it acquires lock first
        txTemplate.executeWithoutResult(status -> {
            AgentTask t = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
            t.setLeaseExpiresAt(Instant.now().minusSeconds(30));
            taskRepository.saveAndFlush(t);
        });

        // Re-grant a valid lease for one race path? Instead, test expired lease:
        // recordWorkerAction sees lease_not_owned, while if worker-1 has active lease finishTask sees worker_owns_task.
        // To race the actual unresolved-action guard against recordWorkerAction, test sequential + concurrent lock serialization:
        txTemplate.executeWithoutResult(status -> {
            AgentTask t = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
            t.setLeaseExpiresAt(Instant.now().plusSeconds(60));
            taskRepository.saveAndFlush(t);
        });

        agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "screen_read", "read_page_content", Map.of("status", "started"),
                "key-norm-race", "started", "#submit"
        );
        agentTaskService.releaseTask(owner, taskId, "worker-1");

        Map<String, Object> blockedNormalFinish = agentTaskService.finishTask(owner, taskId, "completed");
        assertEquals(false, blockedNormalFinish.get("ok"));
        assertEquals("unresolved_action_pending", blockedNormalFinish.get("status"));

        AgentTask stillRunning = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();
        assertEquals("running", stillRunning.getStatus());

        // Concurrently race another recordWorkerAction(started) against finishTask(completed) after finalizing first action
        agentTaskService.claimNextTask(owner, "worker-1", 60, sessionId);
        agentTaskService.recordWorkerAction(
                owner, taskId, "worker-1",
                "screen_read", "read_page_content", Map.of("ok", true, "status", "ok"),
                "key-norm-race", "succeeded", "#submit"
        );

        List<Map<String, Object>> results = runConcurrently(
                () -> agentTaskService.recordWorkerAction(
                        owner, taskId, "worker-1",
                        "screen_read", "read_page_content", Map.of("status", "started"),
                        "key-norm-race-2", "started", "#next"
                ),
                () -> agentTaskService.finishTask(owner, taskId, "completed")
        );

        Map<String, Object> actionRes = results.get(0);
        Map<String, Object> finishRes = results.get(1);
        AgentTask finalTask = taskRepository.findByTaskIdAndUser_Id(taskId, owner.getId()).orElseThrow();

        // While worker-1 owns the active lease, finishTask(completed) is always blocked by worker_owns_task
        // and never races past recordWorkerAction into completed state.
        assertEquals("running", finalTask.getStatus());
        assertEquals(true, actionRes.get("ok"));
        assertEquals(false, finishRes.get("ok"));
        assertTrue(List.of("worker_owns_task", "unresolved_action_pending").contains(finishRes.get("status")));
    }
}
