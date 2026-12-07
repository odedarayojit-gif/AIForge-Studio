package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.FileLeaseConflictException;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;

import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real PostgreSQL Integration Test Suite.
 *
 * Invokes actual production service and repository methods directly against the live PostgreSQL database:
 * 1. Catalog Foreign Key Verification (ON DELETE RESTRICT in pg_constraint)
 * 2. Cascading Delete Prevention (PostgreSQL RESTRICT violation 23001)
 * 3. Concurrent First-Time Row Creation via production repository.insertEmptyRowIfMissing()
 * 4. Monotonic Fencing Generation via production service.acquireLeases() and releaseLeases()
 * 5. Same-Owner Idempotency via production service.acquireLeases()
 * 6. Expired Same-Owner Reacquisition via production service.acquireLeases()
 * 7. Different-Owner Conflict Rejection via production service.acquireLeases()
 * 8. Stale Renewal and Release Rejection via production service.renewLeases() and releaseLeases()
 * 9. Transaction Rollback for Batch Conflict via production service.acquireLeases()
 */
@SpringBootTest
public class ProjectFileLeasePostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("project_file_leases", true);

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

    private static final Logger log = LoggerFactory.getLogger(ProjectFileLeasePostgresIntegrationTest.class);

    private static final String TEST_USER_EMAIL = "postgres_tester@aiforge.com";
    private static final String TEST_TASK_ID = "task-pg-int-1";
    private static final String TEST_WORKER_ID = "worker-pg-node-1";

    @Autowired
    private ProjectFileLeaseService leaseService;

    @Autowired
    private AgentTaskService agentTaskService;

    @Autowired
    private ProjectFileLeaseRepository leaseRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private AgentTaskRepository taskRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private GuardedProjectFileWriterService guardedWriterService;

    @Autowired
    private PhysicalFileWriteTransactionExecutor writerExecutor;

    @Autowired
    private ProjectFileEditService projectFileEditService;

    @Autowired(required = false)
    private com.aiforge.backend.controller.CodeAgentController codeAgentController;

    private User testUser;
    private Project testProject;
    private Long testProjectId;
    private AgentTask testTask;

    @BeforeEach
    void setUpTestData() throws Exception {
        // Ensure versioned migration is executed
        DatabaseMigrationRunner.runMigrations(dataSource);

        // 1. Create or load test user
        testUser = userRepository.findByEmail(TEST_USER_EMAIL).orElseGet(() -> {
            User u = new User();
            u.setName("Postgres Tester");
            u.setEmail(TEST_USER_EMAIL);
            u.setPassword("encodedPassword123");
            return userRepository.save(u);
        });

        // 2. Create or load test project
        testProject = projectRepository.findByProjectPathAndUserEmail("C:/test/aiforge_pg", TEST_USER_EMAIL)
                .orElseGet(() -> {
                    Project p = new Project();
                    p.setName("Integration Test Project");
                    p.setProjectPath("C:/test/aiforge_pg");
                    p.setUserEmail(TEST_USER_EMAIL);
                    p.setCreatedAt(java.time.LocalDateTime.now());
                    return projectRepository.save(p);
                });
        testProjectId = testProject.getId();

        // 3. Create or reset test task
        testTask = taskRepository.findByTaskIdAndUser_Id(TEST_TASK_ID, testUser.getId()).orElseGet(() -> {
            AgentTask t = new AgentTask();
            t.setTaskId(TEST_TASK_ID);
            t.setUser(testUser);
            t.setGoal("PostgreSQL integration test task");
            t.setCreatedAt(Instant.now());
            t.setUpdatedAt(Instant.now());
            return t;
        });
        testTask.setStatus("running");
        testTask.setProject(testProject);
        testTask.setWorkerId(TEST_WORKER_ID);
        testTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        testTask = taskRepository.save(testTask);
    }

    // =========================================================================
    // 1. CATALOG FOREIGN KEY VERIFICATION (pg_constraint)
    // =========================================================================

    @Test
    void testVerifyForeignKeyConstraintCatalog() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            String sql = """
                SELECT
                    c.conname AS constraint_name,
                    c.contype AS constraint_type,
                    c.confdeltype AS on_delete_action,
                    cl.relname AS table_name,
                    fcl.relname AS referenced_table
                FROM pg_constraint c
                JOIN pg_class cl ON c.conrelid = cl.oid
                JOIN pg_class fcl ON c.confrelid = fcl.oid
                WHERE cl.relname = 'project_file_leases'
                  AND c.conname = 'fk_project_file_lease_project'
            """;

            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(sql)) {
                assertTrue(rs.next(), "Foreign key constraint 'fk_project_file_lease_project' must exist in PostgreSQL catalog");

                String constraintName = rs.getString("constraint_name");
                String tableName = rs.getString("table_name");
                String referencedTable = rs.getString("referenced_table");
                String onDeleteAction = rs.getString("on_delete_action");

                assertEquals("fk_project_file_lease_project", constraintName);
                assertEquals("project_file_leases", tableName);
                assertEquals("projects", referencedTable);

                // In PostgreSQL pg_constraint.confdeltype:
                // 'r' = RESTRICT, 'a' = NO ACTION, 'c' = CASCADE
                assertTrue("r".equalsIgnoreCase(onDeleteAction) || "a".equalsIgnoreCase(onDeleteAction),
                        "Foreign key ON DELETE action must be RESTRICT ('r') or NO ACTION ('a'). Actual: " + onDeleteAction);
                assertNotEquals("c", onDeleteAction.toLowerCase(),
                        "ON DELETE CASCADE is strictly prohibited for project_file_leases");
            }
        }
    }

    // =========================================================================
    // 2. PROJECT DELETE BLOCKED BY RESTRICT FOREIGN KEY
    // =========================================================================

    @Test
    void testProjectDeleteBlockedByRestrictForeignKey() throws Exception {
        Project tempProject = new Project();
        tempProject.setName("Deletable Temp Project");
        tempProject.setProjectPath("C:/test/temp_project_" + System.currentTimeMillis());
        tempProject.setUserEmail(TEST_USER_EMAIL);
        tempProject.setCreatedAt(java.time.LocalDateTime.now());
        tempProject = projectRepository.save(tempProject);
        Long tempProjectId = tempProject.getId();

        // Insert a lease row referencing tempProject
        leaseRepository.insertEmptyRowIfMissing(tempProjectId, "temp/locked_file.txt");

        // Attempting to delete tempProject must throw an exception due to ON DELETE RESTRICT
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM projects WHERE id = ?")) {
            ps.setLong(1, tempProjectId);
            SQLException ex = assertThrows(SQLException.class, ps::executeUpdate,
                    "PostgreSQL must prevent project deletion when dependent file lease rows exist");
            // In PostgreSQL: SQLState 23001 is restrict_violation, 23503 is foreign_key_violation
            assertTrue("23001".equals(ex.getSQLState()) || "23503".equals(ex.getSQLState()),
                    "Expected RESTRICT violation (23001) or foreign key violation (23503), got: " + ex.getSQLState());
        }

        // Clean up
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM project_file_leases WHERE project_id = ?")) {
                ps.setLong(1, tempProjectId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM projects WHERE id = ?")) {
                ps.setLong(1, tempProjectId);
                ps.executeUpdate();
            }
        }
    }

    // =========================================================================
    // 3. CONCURRENT FIRST-TIME ROW CREATION VIA REPOSITORY METHOD
    // =========================================================================

    @Test
    void testConcurrentFirstTimeRowCreation_ProductionRepository() throws Exception {
        String path = "concurrent/repo_race_" + System.currentTimeMillis() + ".txt";
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger successCount = new AtomicInteger(0);

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                try {
                    latch.await();
                    // Invokes actual production repository method
                    int rows = leaseRepository.insertEmptyRowIfMissing(testProjectId, path);
                    if (rows > 0) {
                        successCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    fail("Concurrent insertEmptyRowIfMissing failed: " + e.getMessage());
                }
            }));
        }

        latch.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        executor.shutdown();

        // Exactly 1 row inserted, 0 duplicates
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM project_file_leases WHERE project_id = ? AND canonical_relative_path = ?")) {
            ps.setLong(1, testProjectId);
            ps.setString(2, path);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "PostgreSQL UNIQUE constraint must prevent duplicate rows");
            }
        }
        assertEquals(1, successCount.get(), "Exactly one thread reports affected rows = 1");
    }

    // =========================================================================
    // 4. MONOTONIC FENCING GENERATION VIA PRODUCTION SERVICE METHODS
    // =========================================================================

    @Test
    void testMonotonicFencingGeneration_ProductionService() {
        String path = "service/monotonic_" + System.currentTimeMillis() + ".txt";

        // Step 1: First acquisition via production service -> token 1
        FileLeaseAcquireRequest acquireReq1 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        FileLeaseResponse res1 = leaseService.acquireLeases(testUser, testProjectId, acquireReq1);
        assertTrue(res1.success());
        assertEquals(1L, res1.leases().get(0).fencingToken(), "First acquisition must return fencing token 1");
        assertEquals(ProjectFileLease.STATE_HELD, res1.leases().get(0).state());

        // Step 2: Release via production service -> token remains 1, state RELEASED
        FileLeaseReleaseRequest releaseReq = new FileLeaseReleaseRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(new FileLeaseTokenItem(path, 1L))
        );
        FileLeaseResponse resRelease = leaseService.releaseLeases(testUser, testProjectId, releaseReq);
        assertTrue(resRelease.success());
        assertEquals(1L, resRelease.leases().get(0).fencingToken());
        assertEquals(ProjectFileLease.STATE_RELEASED, resRelease.leases().get(0).state());

        // Step 3: Re-acquire via production service -> token increments to 2
        FileLeaseAcquireRequest acquireReq2 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        FileLeaseResponse res2 = leaseService.acquireLeases(testUser, testProjectId, acquireReq2);
        assertTrue(res2.success());
        assertEquals(2L, res2.leases().get(0).fencingToken(), "Re-acquisition after release must increment token (1 -> 2)");
        assertEquals(ProjectFileLease.STATE_HELD, res2.leases().get(0).state());
    }

    // =========================================================================
    // 5. SAME-OWNER IDEMPOTENCY VIA PRODUCTION SERVICE METHOD
    // =========================================================================

    @Test
    void testSameOwnerIdempotency_ProductionService() {
        String path = "service/idempotent_" + System.currentTimeMillis() + ".txt";

        FileLeaseAcquireRequest req1 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        FileLeaseResponse res1 = leaseService.acquireLeases(testUser, testProjectId, req1);
        long token1 = res1.leases().get(0).fencingToken();

        // Same active owner acquires again -> token must NOT change
        FileLeaseAcquireRequest req2 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 120
        );
        FileLeaseResponse res2 = leaseService.acquireLeases(testUser, testProjectId, req2);
        assertEquals(token1, res2.leases().get(0).fencingToken(), "Same owner reacquisition must retain fencing token");
    }

    // =========================================================================
    // 6. EXPIRED SAME-OWNER REACQUISITION VIA PRODUCTION SERVICE METHOD
    // =========================================================================

    @Test
    void testExpiredSameOwnerReacquisition_ProductionService() throws Exception {
        String path = "service/expired_" + System.currentTimeMillis() + ".txt";

        // Initial acquire -> token 1
        FileLeaseAcquireRequest req1 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        FileLeaseResponse res1 = leaseService.acquireLeases(testUser, testProjectId, req1);
        assertEquals(1L, res1.leases().get(0).fencingToken());

        // Fast-forward expiration in PostgreSQL to the past
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                UPDATE project_file_leases
                SET lease_expires_at = clock_timestamp() - interval '10 seconds'
                WHERE project_id = ? AND canonical_relative_path = ?
             """)) {
            ps.setLong(1, testProjectId);
            ps.setString(2, path);
            ps.executeUpdate();
        }

        // Reacquire expired lease -> token increments to 2
        FileLeaseAcquireRequest req2 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        FileLeaseResponse res2 = leaseService.acquireLeases(testUser, testProjectId, req2);
        assertEquals(2L, res2.leases().get(0).fencingToken(), "Expired lease reacquisition must increment token (1 -> 2)");
    }

    // =========================================================================
    // 7. DIFFERENT-OWNER CONFLICT REJECTION VIA PRODUCTION SERVICE METHOD
    // =========================================================================

    @Test
    void testDifferentOwnerConflict_ProductionService() {
        String path = "service/conflict_" + System.currentTimeMillis() + ".txt";

        // Task 1 acquires
        FileLeaseAcquireRequest req1 = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        leaseService.acquireLeases(testUser, testProjectId, req1);

        // Task 2 setup
        String otherTaskId = "task-pg-int-2";
        String otherWorkerId = "worker-pg-node-2";
        AgentTask otherTask = taskRepository.findByTaskIdAndUser_Id(otherTaskId, testUser.getId()).orElseGet(() -> {
            AgentTask t = new AgentTask();
            t.setTaskId(otherTaskId);
            t.setUser(testUser);
            t.setGoal("Other task");
            t.setCreatedAt(Instant.now());
            t.setUpdatedAt(Instant.now());
            return t;
        });
        otherTask.setStatus("running");
        otherTask.setProject(testProject);
        otherTask.setWorkerId(otherWorkerId);
        otherTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskRepository.save(otherTask);

        // Task 2 attempts acquisition -> must throw FileLeaseConflictException
        FileLeaseAcquireRequest req2 = new FileLeaseAcquireRequest(
                otherTaskId, otherWorkerId, List.of(path), 60
        );
        FileLeaseConflictException ex = assertThrows(FileLeaseConflictException.class, () ->
                leaseService.acquireLeases(testUser, testProjectId, req2)
        );
        assertEquals(path, ex.getConflictPath());
        assertEquals(TEST_TASK_ID, ex.getActiveTaskId());
        assertEquals(TEST_WORKER_ID, ex.getActiveWorkerId());
    }

    // =========================================================================
    // 8. STALE RENEWAL AND RELEASE VIA PRODUCTION SERVICE METHODS
    // =========================================================================

    @Test
    void testStaleRenewalAndRelease_ProductionService() {
        String path = "service/stale_" + System.currentTimeMillis() + ".txt";

        FileLeaseAcquireRequest req = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(path), 60
        );
        FileLeaseResponse res = leaseService.acquireLeases(testUser, testProjectId, req);
        long validToken = res.leases().get(0).fencingToken();

        // Stale renewal with token 999
        FileLeaseRenewRequest renewReq = new FileLeaseRenewRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(new FileLeaseTokenItem(path, validToken + 999L)), 60
        );
        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.renewLeases(testUser, testProjectId, renewReq)
        );

        // Stale release with token 999
        FileLeaseReleaseRequest releaseReq = new FileLeaseReleaseRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(new FileLeaseTokenItem(path, validToken + 999L))
        );
        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.releaseLeases(testUser, testProjectId, releaseReq)
        );
    }

    // =========================================================================
    // 9. TRANSACTION ROLLBACK FOR BATCH CONFLICT VIA PRODUCTION SERVICE METHOD
    // =========================================================================

    @Test
    void testTransactionRollbackForBatchConflict_ProductionService() {
        String fileA = "service/rollback_a_" + System.currentTimeMillis() + ".txt";
        String fileB = "service/rollback_b_" + System.currentTimeMillis() + ".txt";

        // Setup Task 2 holding fileB
        String otherTaskId = "task-pg-int-holder";
        String otherWorkerId = "worker-pg-node-holder";
        AgentTask holderTask = taskRepository.findByTaskIdAndUser_Id(otherTaskId, testUser.getId()).orElseGet(() -> {
            AgentTask t = new AgentTask();
            t.setTaskId(otherTaskId);
            t.setUser(testUser);
            t.setGoal("Holder task");
            t.setCreatedAt(Instant.now());
            t.setUpdatedAt(Instant.now());
            return t;
        });
        holderTask.setStatus("running");
        holderTask.setProject(testProject);
        holderTask.setWorkerId(otherWorkerId);
        holderTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskRepository.save(holderTask);

        leaseService.acquireLeases(testUser, testProjectId,
                new FileLeaseAcquireRequest(otherTaskId, otherWorkerId, List.of(fileB), 60)
        );

        // Task 1 attempts batch acquisition of [fileA, fileB] -> fileB causes conflict
        FileLeaseAcquireRequest batchReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(fileA, fileB), 60
        );
        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.acquireLeases(testUser, testProjectId, batchReq)
        );

        // Verify fileA was cleanly rolled back in PostgreSQL and was NOT acquired by Task 1
        ProjectFileLease leaseA = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, fileA).orElse(null);
        if (leaseA != null) {
            assertNotEquals(TEST_TASK_ID, leaseA.getTaskId(), "fileA must not be held by Task 1 after batch transaction rollback");
            assertEquals(ProjectFileLease.STATE_RELEASED, leaseA.getState());
        }
    }

    // =========================================================================
    // 10. CATALOG FOREIGN KEY: agent_tasks.project_id -> projects.id (RESTRICT)
    // =========================================================================

    @Test
    void testAgentTasksProjectForeignKeyCatalog() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            String sql = """
                SELECT
                    c.conname AS constraint_name,
                    c.contype AS constraint_type,
                    c.confdeltype AS on_delete_action,
                    cl.relname AS table_name,
                    att.attname AS column_name,
                    fcl.relname AS referenced_table,
                    fatt.attname AS referenced_column
                FROM pg_constraint c
                JOIN pg_class cl ON c.conrelid = cl.oid
                JOIN pg_class fcl ON c.confrelid = fcl.oid
                JOIN pg_attribute att ON att.attrelid = c.conrelid AND att.attnum = c.conkey[1]
                JOIN pg_attribute fatt ON fatt.attrelid = c.confrelid AND fatt.attnum = c.confkey[1]
                WHERE cl.relname = 'agent_tasks'
                  AND c.conname = 'fk_agent_tasks_project'
            """;

            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery(sql)) {
                assertTrue(rs.next(), "Foreign key constraint 'fk_agent_tasks_project' must exist in PostgreSQL catalog");

                assertEquals("fk_agent_tasks_project", rs.getString("constraint_name"));
                assertEquals("agent_tasks", rs.getString("table_name"));
                assertEquals("project_id", rs.getString("column_name"));
                assertEquals("projects", rs.getString("referenced_table"));
                assertEquals("id", rs.getString("referenced_column"));

                String onDeleteAction = rs.getString("on_delete_action");
                assertEquals("r", onDeleteAction.toLowerCase(),
                        "Foreign key ON DELETE action must be strictly RESTRICT ('r'). Actual: " + onDeleteAction);
            }
        }
    }

    // =========================================================================
    // 11. REPOSITORY SCOPED QUERY: taskId + userId + projectId
    // =========================================================================

    @Test
    void testAgentTaskRepositoryScopedLookupPostgres() {
        Optional<AgentTask> found = taskRepository.findByTaskIdAndUser_IdAndProject_Id(
                TEST_TASK_ID,
                testUser.getId(),
                testProjectId
        );
        assertTrue(found.isPresent(), "Task must be found with matching taskId, userId, and projectId");
        assertEquals(TEST_TASK_ID, found.get().getTaskId());
        assertEquals(testProjectId, found.get().getProject().getId());

        // Mismatched project ID returns empty
        Optional<AgentTask> notFound = taskRepository.findByTaskIdAndUser_IdAndProject_Id(
                TEST_TASK_ID,
                testUser.getId(),
                999999L
        );
        assertTrue(notFound.isEmpty(), "Task lookup must return empty when projectId does not match");
    }

    // =========================================================================
    // 12. PROJECT DELETION BLOCKED BY AGENT_TASKS RESTRICT FOREIGN KEY
    // =========================================================================

    @Test
    void testProjectDeleteBlockedByAgentTasksRestrictForeignKey() throws Exception {
        Project tempProject = new Project();
        tempProject.setName("Deletable Temp Project for Tasks");
        tempProject.setProjectPath("C:/test/temp_proj_tasks_" + System.currentTimeMillis());
        tempProject.setUserEmail(TEST_USER_EMAIL);
        tempProject.setCreatedAt(java.time.LocalDateTime.now());
        tempProject = projectRepository.save(tempProject);
        Long tempProjectId = tempProject.getId();

        String tempTaskId = "task-restrict-" + System.currentTimeMillis();
        AgentTask task = new AgentTask();
        task.setTaskId(tempTaskId);
        task.setUser(testUser);
        task.setProject(tempProject);
        task.setGoal("Testing RESTRICT constraint on agent_tasks.project_id");
        task.setStatus("queued");
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);

        // Attempting to delete tempProject must throw an exception due to ON DELETE RESTRICT on agent_tasks
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM projects WHERE id = ?")) {
            ps.setLong(1, tempProjectId);
            SQLException ex = assertThrows(SQLException.class, ps::executeUpdate,
                    "PostgreSQL must prevent project deletion when dependent agent_tasks exist");
            // In PostgreSQL: SQLState 23001 is restrict_violation, 23503 is foreign_key_violation
            assertTrue("23001".equals(ex.getSQLState()) || "23503".equals(ex.getSQLState()),
                    "Expected RESTRICT violation (23001) or foreign key violation (23503), got: " + ex.getSQLState());
        }

        // Clean up
        taskRepository.delete(task);
        projectRepository.delete(tempProject);
    }

    // =========================================================================
    // 13. CONFIRM NULL PROJECT_ID AGENT_TASKS REMAIN UNCHANGED
    // =========================================================================

    @Test
    void testNullProjectIdAgentTasksRemainUnchanged() {
        String nullProjTaskId = "task-null-proj-" + System.currentTimeMillis();
        AgentTask task = new AgentTask();
        task.setTaskId(nullProjTaskId);
        task.setUser(testUser);
        task.setProject(null);
        task.setGoal("Non-project generic task");
        task.setStatus("queued");
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        AgentTask saved = taskRepository.save(task);

        Optional<AgentTask> fetched = taskRepository.findByTaskIdAndUser_Id(nullProjTaskId, testUser.getId());
        assertTrue(fetched.isPresent());
        assertNull(fetched.get().getProject(), "Non-project tasks must preserve null project_id");

        taskRepository.delete(saved);
    }

    // =========================================================================
    // 14. SCOPED PESSIMISTIC LOCK QUERY: findByTaskIdAndUser_IdAndProject_IdForUpdate
    // =========================================================================

    @Test
    void testAgentTaskRepositoryScopedPessimisticLockPostgres() throws Exception {
        TransactionTemplate tx1 = new TransactionTemplate(transactionManager);
        tx1.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate tx2 = new TransactionTemplate(transactionManager);
        tx2.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        CountDownLatch tx1HoldingLock = new CountDownLatch(1);
        CountDownLatch tx1CanRelease = new CountDownLatch(1);
        CountDownLatch tx2ReadyToLock = new CountDownLatch(1);

        AtomicInteger tx1Pid = new AtomicInteger(0);
        AtomicInteger tx2Pid = new AtomicInteger(0);
        AtomicBoolean tx2AcquiredLock = new AtomicBoolean(false);
        AtomicLong tx2AcquireTimestamp = new AtomicLong(0);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            // 1. Transaction 1 locks the AgentTask row using findByTaskIdAndUser_IdAndProject_IdForUpdate
            // and captures its PostgreSQL backend PID using SELECT pg_backend_pid() while holding the lock.
            Future<?> future1 = executor.submit(() -> {
                tx1.execute(status -> {
                    Optional<AgentTask> lockedTask = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                            TEST_TASK_ID,
                            testUser.getId(),
                            testProjectId
                    );
                    assertTrue(lockedTask.isPresent(), "Transaction 1 must retrieve the task via scoped lock query");
                    assertEquals(TEST_TASK_ID, lockedTask.get().getTaskId());
                    assertEquals(testProjectId, lockedTask.get().getProject().getId());
                    assertEquals(testUser.getId(), lockedTask.get().getUser().getId());

                    // Capture Transaction 1's PostgreSQL backend PID while holding the row lock
                    Number p1 = (Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult();
                    tx1Pid.set(p1.intValue());

                    // Signal that Transaction 1 holds the pessimistic lock and has captured its PID
                    tx1HoldingLock.countDown();

                    // Hold lock until PostgreSQL confirms Transaction 2 is blocked by Transaction 1
                    try {
                        assertTrue(tx1CanRelease.await(10, TimeUnit.SECONDS),
                                "Transaction 1 timed out waiting to release");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Transaction 1 interrupted waiting for release", e);
                    }
                    return null;
                });
            });

            // Wait for Transaction 1 to lock the row and record its backend PID
            assertTrue(tx1HoldingLock.await(5, TimeUnit.SECONDS),
                    "Transaction 1 failed to acquire initial lock and record backend PID");
            assertTrue(tx1Pid.get() > 0, "Transaction 1 must have a valid PostgreSQL backend PID");

            // 2. Transaction 2 captures its backend PID before executing its locking query
            Future<?> future2 = executor.submit(() -> {
                tx2.execute(status -> {
                    // Capture Transaction 2's backend PID before its locking query
                    Number p2 = (Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult();
                    tx2Pid.set(p2.intValue());

                    // Signal that Transaction 2 has captured its PID and is about to issue the locking query
                    tx2ReadyToLock.countDown();

                    Optional<AgentTask> lockedTask = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                            TEST_TASK_ID,
                            testUser.getId(),
                            testProjectId
                    );
                    tx2AcquireTimestamp.set(System.currentTimeMillis());
                    tx2AcquiredLock.set(true);
                    assertTrue(lockedTask.isPresent(), "Transaction 2 must retrieve the task after Tx1 commits");
                    return null;
                });
            });

            // Wait for Transaction 2 to capture its PID and begin the locking query
            assertTrue(tx2ReadyToLock.await(5, TimeUnit.SECONDS),
                    "Transaction 2 failed to capture backend PID before locking query");
            assertTrue(tx2Pid.get() > 0, "Transaction 2 must have a valid PostgreSQL backend PID");
            assertNotEquals(tx1Pid.get(), tx2Pid.get(),
                    "Transaction 1 and Transaction 2 must run on distinct PostgreSQL backend connections");

            // 3. While Transaction 1 still holds the row lock, verify from a separate connection that PostgreSQL
            // reports Transaction 2 as blocked by Transaction 1 using pg_blocking_pids()
            // 4. Use bounded polling with a clear timeout (no arbitrary sleep as proof of blocking).
            boolean isBlocked = false;
            long deadline = System.currentTimeMillis() + 5000;
            String blockingCheckSql = "SELECT 1 FROM unnest(pg_blocking_pids(?)) AS bpid WHERE bpid = ?";

            try (Connection observerConn = dataSource.getConnection();
                 PreparedStatement ps = observerConn.prepareStatement(blockingCheckSql)) {
                ps.setInt(1, tx2Pid.get());
                ps.setInt(2, tx1Pid.get());

                while (System.currentTimeMillis() < deadline) {
                    if (future2.isDone()) {
                        break;
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            isBlocked = true;
                            break;
                        }
                    }
                    Thread.sleep(25);
                }
            }

            // Direct PostgreSQL catalog verification of lock wait
            assertTrue(isBlocked, "PostgreSQL pg_blocking_pids must report Transaction 2 (PID " + tx2Pid.get()
                    + ") as blocked by Transaction 1 (PID " + tx1Pid.get() + ")");
            assertFalse(tx2AcquiredLock.get(), "Transaction 2 must not acquire the lock while Transaction 1 holds it");
            assertFalse(future2.isDone(), "Transaction 2 must remain blocked waiting for Transaction 1 to commit");

            // 5. Release Transaction 1 only after PostgreSQL confirms the blocking relationship
            long releaseTime = System.currentTimeMillis();
            tx1CanRelease.countDown();

            future1.get(5, TimeUnit.SECONDS);
            future2.get(5, TimeUnit.SECONDS);

            // 6. Verify Transaction 2 acquires the row after Transaction 1 commits
            assertTrue(tx2AcquiredLock.get(),
                    "Transaction 2 must have successfully acquired the lock after Transaction 1 committed");
            assertTrue(tx2AcquireTimestamp.get() >= releaseTime,
                    "Transaction 2 must acquire lock after Transaction 1 releases it");
        } finally {
            // 7. Clean up gracefully so test failures never leak unreleased locks, latches, or threads
            tx1CanRelease.countDown();
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Executor did not terminate cleanly within 5 seconds");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // Verification 3, 4, 5: Negative isolation checks
        TransactionTemplate readOnlyTx = new TransactionTemplate(transactionManager);
        readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        readOnlyTx.execute(status -> {
            // Verification 3: A different user ID cannot retrieve/lock that task
            Optional<AgentTask> differentUser = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                    TEST_TASK_ID,
                    999999L,
                    testProjectId
            );
            assertTrue(differentUser.isEmpty(), "Mismatched userId must not retrieve or lock the task");

            // Verification 4: A different project ID cannot retrieve/lock that task
            Optional<AgentTask> differentProject = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                    TEST_TASK_ID,
                    testUser.getId(),
                    999999L
            );
            assertTrue(differentProject.isEmpty(), "Mismatched projectId must not retrieve or lock the task");

            // Verification 5: A different task ID cannot retrieve/lock that task
            Optional<AgentTask> differentTask = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                    "non-existent-task-id",
                    testUser.getId(),
                    testProjectId
            );
            assertTrue(differentTask.isEmpty(), "Mismatched taskId must not retrieve or lock the task");

            return null;
        });
    }

    // =========================================================================
    // 15. AGENTTASK ROW LOCKING BLOCKS CONCURRENT ACQUIRE_LEASES
    // =========================================================================

    @Test
    void testAcquireLeasesBlocksOnAgentTaskRowLock() throws Exception {
        TransactionTemplate tx1 = new TransactionTemplate(transactionManager);
        tx1.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate tx2 = new TransactionTemplate(transactionManager);
        tx2.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        CountDownLatch tx1HoldingLock = new CountDownLatch(1);
        CountDownLatch tx1CanRelease = new CountDownLatch(1);
        CountDownLatch tx2ReadyToLock = new CountDownLatch(1);

        AtomicInteger tx1Pid = new AtomicInteger(0);
        AtomicInteger tx2Pid = new AtomicInteger(0);
        AtomicBoolean tx2AcquireCompleted = new AtomicBoolean(false);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        String testPath = "blocking/task_lock_" + System.currentTimeMillis() + ".txt";

        try {
            // 1. Transaction 1 locks the AgentTask row using scoped pessimistic query and holds it
            Future<?> future1 = executor.submit(() -> {
                tx1.execute(status -> {
                    Optional<AgentTask> lockedTask = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                            TEST_TASK_ID,
                            testUser.getId(),
                            testProjectId
                    );
                    assertTrue(lockedTask.isPresent(), "Tx1 must lock the AgentTask row");

                    // Capture Tx1 PostgreSQL backend PID while holding the row lock
                    Number p1 = (Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult();
                    tx1Pid.set(p1.intValue());

                    tx1HoldingLock.countDown();

                    try {
                        assertTrue(tx1CanRelease.await(10, TimeUnit.SECONDS), "Tx1 timed out waiting to release");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Tx1 interrupted", e);
                    }
                    return null;
                });
            });

            assertTrue(tx1HoldingLock.await(5, TimeUnit.SECONDS), "Tx1 failed to acquire AgentTask row lock");
            assertTrue(tx1Pid.get() > 0, "Tx1 must record a valid backend PID");

            // 2. Transaction 2 runs acquireLeases() inside an explicit TransactionTemplate transaction
            FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                    TEST_TASK_ID,
                    TEST_WORKER_ID,
                    List.of(testPath),
                    60
            );

            Future<FileLeaseResponse> future2 = executor.submit(() -> {
                return tx2.execute(status -> {
                    // Capture Tx2's actual backend PID inside that same transaction before calling acquireLeases()
                    Number p2 = (Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult();
                    tx2Pid.set(p2.intValue());

                    tx2ReadyToLock.countDown();

                    FileLeaseResponse resp = leaseService.acquireLeases(testUser, testProjectId, request);
                    tx2AcquireCompleted.set(true);
                    return resp;
                });
            });

            assertTrue(tx2ReadyToLock.await(5, TimeUnit.SECONDS), "Tx2 failed to capture backend PID before calling acquireLeases()");
            assertTrue(tx2Pid.get() > 0, "Tx2 must record a valid backend PID");
            assertNotEquals(tx1Pid.get(), tx2Pid.get(), "Tx1 and Tx2 must run on distinct connections");

            // 3. From an independent observer connection, poll pg_blocking_pids(tx2Pid) and verify it contains exactly Tx1 PID.
            // Do not accept an unrelated blocked session as proof.
            boolean isBlockedByTx1 = false;
            long deadline = System.currentTimeMillis() + 5000;
            String checkBlockingSql = "SELECT 1 FROM unnest(pg_blocking_pids(?)) AS bpid WHERE bpid = ?";

            try (Connection observerConn = dataSource.getConnection();
                 PreparedStatement ps = observerConn.prepareStatement(checkBlockingSql)) {
                ps.setInt(1, tx2Pid.get());
                ps.setInt(2, tx1Pid.get());

                while (System.currentTimeMillis() < deadline) {
                    if (future2.isDone()) {
                        break;
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            isBlockedByTx1 = true;
                            break;
                        }
                    }
                    Thread.sleep(25);
                }
            }

            assertTrue(isBlockedByTx1, "PostgreSQL pg_blocking_pids(" + tx2Pid.get()
                    + ") must contain exactly Tx1 PID " + tx1Pid.get());
            assertFalse(tx2AcquireCompleted.get(), "acquireLeases must not complete while Tx1 holds AgentTask row lock");
            assertFalse(future2.isDone(), "Transaction 2 future must remain blocked in PostgreSQL");

            // 4. Release Tx1 only after this exact blocking relationship is confirmed
            tx1CanRelease.countDown();

            future1.get(5, TimeUnit.SECONDS);
            FileLeaseResponse response2 = future2.get(5, TimeUnit.SECONDS);

            // 5. Verify Tx2 completes successfully after Tx1 commits
            assertTrue(tx2AcquireCompleted.get(), "acquireLeases must complete after Tx1 releases AgentTask row lock");
            assertNotNull(response2);
            assertTrue(response2.success());
            assertEquals(1, response2.leases().size());
            assertEquals(ProjectFileLease.STATE_HELD, response2.leases().get(0).state());
        } finally {
            // 6. Put executor shutdown, latch release and bounded termination in an outer finally block
            tx1CanRelease.countDown();
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Executor did not terminate cleanly");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // =========================================================================
    // 16. AGENT TASK EXPIRY WHILE BLOCKED ON FILE LEASE ROW LOCK (POSTGRESQL)
    // =========================================================================

    @Test
    void testAgentTaskExpiryWhileBlockedOnFileLeaseLock_DetectedAfterLockAcquisitionPostgres() throws Exception {
        TransactionTemplate tx1 = new TransactionTemplate(transactionManager);
        tx1.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate tx2 = new TransactionTemplate(transactionManager);
        tx2.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        CountDownLatch tx1HoldingFileLock = new CountDownLatch(1);
        CountDownLatch tx1CanRelease = new CountDownLatch(1);
        CountDownLatch tx2ReadyToLock = new CountDownLatch(1);

        AtomicInteger tx1Pid = new AtomicInteger(0);
        AtomicInteger tx2Pid = new AtomicInteger(0);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        String testPath = "blocking/wait_expiry_" + System.currentTimeMillis() + ".txt";
        String canonicalPath = ProjectFileLeaseService.canonicalizePath(testPath);

        // 1. Create or ensure the placeholder ProjectFileLease row exists for test project and canonical path
        leaseRepository.insertEmptyRowIfMissing(testProjectId, canonicalPath);
        Optional<ProjectFileLease> initialOpt = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonicalPath);
        assertTrue(initialOpt.isPresent(), "Placeholder ProjectFileLease row must exist");
        ProjectFileLease initial = initialOpt.get();
        String expectedState = initial.getState();
        String expectedTaskId = initial.getTaskId();
        String expectedWorkerId = initial.getWorkerId();
        long expectedFencingToken = initial.getFencingToken();
        Instant expectedExpiresAt = initial.getLeaseExpiresAt();

        // 2. Set the AgentTask lease expiry to a short future timestamp obtained from PostgreSQL clock_timestamp()
        String waitTaskId = "task-wait-expiry-" + System.currentTimeMillis();
        AgentTask waitTask = new AgentTask();
        waitTask.setTaskId(waitTaskId);
        waitTask.setUser(testUser);
        waitTask.setProject(testProject);
        waitTask.setGoal("Test task expiry after file-lease lock wait");
        waitTask.setStatus("running");
        waitTask.setWorkerId(TEST_WORKER_ID);

        Instant dbNow = leaseRepository.getPostgresClockTimestamp();
        Instant taskExpiry = dbNow.plusMillis(1000); // 1.0 second in the future
        waitTask.setLeaseExpiresAt(taskExpiry);
        waitTask.setCreatedAt(dbNow);
        waitTask.setUpdatedAt(dbNow);
        waitTask = taskRepository.save(waitTask);

        try {
            // 3. Transaction 1 must acquire and hold findByProjectIdAndCanonicalPathForUpdate() for that file row.
            // Capture its backend PID after locking.
            Future<?> future1 = executor.submit(() -> {
                tx1.execute(status -> {
                    Optional<ProjectFileLease> lockedRow = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(
                            testProjectId,
                            canonicalPath
                    );
                    assertTrue(lockedRow.isPresent(), "Tx1 must acquire the file-lease row lock");

                    Number p1 = (Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult();
                    tx1Pid.set(p1.intValue());

                    tx1HoldingFileLock.countDown();

                    try {
                        assertTrue(tx1CanRelease.await(10, TimeUnit.SECONDS), "Tx1 timed out waiting to release file lock");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Tx1 interrupted waiting for release", e);
                    }
                    return null;
                });
            });

            assertTrue(tx1HoldingFileLock.await(5, TimeUnit.SECONDS), "Tx1 failed to acquire file-lease row lock");
            assertTrue(tx1Pid.get() > 0, "Tx1 must record a valid backend PID");

            // 4. Transaction 2 must execute leaseService.acquireLeases() inside an explicit TransactionTemplate transaction.
            // Capture its backend PID inside that same transaction before calling the service.
            FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                    waitTaskId,
                    TEST_WORKER_ID,
                    List.of(testPath),
                    60
            );

            Future<FileLeaseResponse> future2 = executor.submit(() -> {
                return tx2.execute(status -> {
                    Number p2 = (Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult();
                    tx2Pid.set(p2.intValue());

                    tx2ReadyToLock.countDown();

                    return leaseService.acquireLeases(testUser, testProjectId, request);
                });
            });

            assertTrue(tx2ReadyToLock.await(5, TimeUnit.SECONDS), "Tx2 failed to capture backend PID before calling service");
            assertTrue(tx2Pid.get() > 0, "Tx2 must record a valid backend PID");
            assertNotEquals(tx1Pid.get(), tx2Pid.get(), "Tx1 and Tx2 must run on distinct connections");

            // 5. Use an independent observer connection and bounded polling of pg_blocking_pids(tx2Pid)
            // to verify that PostgreSQL reports Tx2 blocked by Tx1 specifically on the file-lease row.
            boolean isBlockedByTx1 = false;
            long deadline = System.currentTimeMillis() + 5000;
            String checkBlockingSql = "SELECT 1 FROM unnest(pg_blocking_pids(?)) AS bpid WHERE bpid = ?";

            try (Connection observerConn = dataSource.getConnection();
                 PreparedStatement ps = observerConn.prepareStatement(checkBlockingSql)) {
                ps.setInt(1, tx2Pid.get());
                ps.setInt(2, tx1Pid.get());

                while (System.currentTimeMillis() < deadline) {
                    if (future2.isDone()) {
                        break;
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            isBlockedByTx1 = true;
                            break;
                        }
                    }
                    Thread.sleep(25);
                }
            }

            assertTrue(isBlockedByTx1, "PostgreSQL pg_blocking_pids(" + tx2Pid.get()
                    + ") must report Tx2 blocked by Tx1 (PID " + tx1Pid.get() + ") on file-lease row");
            assertFalse(future2.isDone(), "Tx2 must remain blocked in PostgreSQL while Tx1 holds the file-lease row lock");

            // 6. Keep Tx1 holding the file row until PostgreSQL time has passed the AgentTask lease expiry,
            // but remain within the configured 3000 ms lock timeout.
            long expiryWaitDeadline = System.currentTimeMillis() + 2500;
            boolean expiryPassed = false;
            while (System.currentTimeMillis() < expiryWaitDeadline) {
                Instant currentDbTime = leaseRepository.getPostgresClockTimestamp();
                if (currentDbTime.isAfter(taskExpiry)) {
                    expiryPassed = true;
                    break;
                }
                Thread.sleep(25);
            }
            assertTrue(expiryPassed, "PostgreSQL clock must pass AgentTask lease expiry before releasing Tx1");

            // 7. Release Tx1 only after the expiry timestamp has passed.
            tx1CanRelease.countDown();

            future1.get(5, TimeUnit.SECONDS);

            // 8. Verify Tx2 resumes, obtains the file row, performs its fresh PostgreSQL clock validation,
            // and rejects the operation with the expected expired-task response.
            ExecutionException ee = assertThrows(ExecutionException.class, () -> future2.get(5, TimeUnit.SECONDS));
            Throwable cause = ee.getCause();
            assertInstanceOf(ResponseStatusException.class, cause, "Tx2 must fail with ResponseStatusException");
            ResponseStatusException rse = (ResponseStatusException) cause;
            assertEquals(HttpStatus.FORBIDDEN, rse.getStatusCode(), "Expected 403 FORBIDDEN when task expires while waiting");
            assertTrue(rse.getReason() != null && rse.getReason().contains("expired"),
                    "Reason must indicate expired task lease, got: " + rse.getReason());

            // 9. Assert the existing file-lease row was not changed: state, task ID, worker ID, fencing token and expiry
            Optional<ProjectFileLease> afterOpt = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonicalPath);
            assertTrue(afterOpt.isPresent(), "File lease row must still exist");
            ProjectFileLease after = afterOpt.get();
            assertEquals(expectedState, after.getState(), "State must remain unchanged");
            assertEquals(expectedTaskId, after.getTaskId(), "Task ID must remain unchanged");
            assertEquals(expectedWorkerId, after.getWorkerId(), "Worker ID must remain unchanged");
            assertEquals(expectedFencingToken, after.getFencingToken(), "Fencing token must remain unchanged");
            assertEquals(expectedExpiresAt, after.getLeaseExpiresAt(), "Lease expiry must remain unchanged");
        } finally {
            // 10. Use bounded waits and put latch release, executor shutdown, and termination in finally blocks.
            // Ensure no transaction or thread leaks on assertion failure.
            tx1CanRelease.countDown();
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Executor did not terminate cleanly");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (waitTask != null) {
                try {
                    taskRepository.delete(waitTask);
                } catch (Exception ignored) {
                }
            }
        }
    }

    // =========================================================================
    // 17. DETERMINISTIC TASK FILE-LEASE CLEANUP PRIMITIVE (STEP 4A)
    // =========================================================================

    @Test
    void testDeterministicTaskFileLeaseCleanup_Postgres() {
        // 1. Create owning task and another task
        String cleanupTaskId = "task-cleanup-" + System.currentTimeMillis();
        AgentTask cleanupTask = new AgentTask();
        cleanupTask.setTaskId(cleanupTaskId);
        cleanupTask.setUser(testUser);
        cleanupTask.setProject(testProject);
        cleanupTask.setGoal("Test deterministic task file-lease cleanup");
        cleanupTask.setStatus("running");
        cleanupTask.setWorkerId(TEST_WORKER_ID);
        cleanupTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        cleanupTask.setCreatedAt(Instant.now());
        cleanupTask.setUpdatedAt(Instant.now());
        cleanupTask = taskRepository.save(cleanupTask);

        String otherTaskId = "task-other-" + System.currentTimeMillis();
        AgentTask otherTask = new AgentTask();
        otherTask.setTaskId(otherTaskId);
        otherTask.setUser(testUser);
        otherTask.setProject(testProject);
        otherTask.setGoal("Other task that should not be cleaned up");
        otherTask.setStatus("running");
        otherTask.setWorkerId("other-worker");
        otherTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        otherTask.setCreatedAt(Instant.now());
        otherTask.setUpdatedAt(Instant.now());
        otherTask = taskRepository.save(otherTask);

        try {
            // Acquire multiple HELD leases for cleanupTaskId in deliberately unsorted order
            List<String> unsortedPaths = List.of(
                    "cleanup/z_zebra_" + System.currentTimeMillis() + ".txt",
                    "cleanup/a_apple_" + System.currentTimeMillis() + ".txt",
                    "cleanup/m_mango_" + System.currentTimeMillis() + ".txt"
            );
            FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                    cleanupTaskId, TEST_WORKER_ID, unsortedPaths, 60
            );
            FileLeaseResponse acquireResp = leaseService.acquireLeases(testUser, testProjectId, acquireReq);
            assertTrue(acquireResp.success());
            assertEquals(3, acquireResp.leases().size());

            Map<String, Long> initialTokens = new HashMap<>();
            Map<String, Instant> initialAcquiredAt = new HashMap<>();
            for (FileLeaseDto dto : acquireResp.leases()) {
                initialTokens.put(dto.path(), dto.fencingToken());
                initialAcquiredAt.put(dto.path(), dto.acquiredAt());
            }

            // Acquire lease for otherTaskId
            String otherPath = "cleanup/other_" + System.currentTimeMillis() + ".txt";
            FileLeaseAcquireRequest otherAcquireReq = new FileLeaseAcquireRequest(
                    otherTaskId, "other-worker", List.of(otherPath), 60
            );
            FileLeaseResponse otherAcquireResp = leaseService.acquireLeases(testUser, testProjectId, otherAcquireReq);
            assertTrue(otherAcquireResp.success());
            long otherInitialToken = otherAcquireResp.leases().get(0).fencingToken();

            // 2. Begin a transaction and lock the owning AgentTask row first using scoped FOR UPDATE query
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            Instant beforeCleanupTime = leaseRepository.getPostgresClockTimestamp();

            Integer releasedCount = tx.execute(status -> {
                Optional<AgentTask> lockedTask = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                        cleanupTaskId, testUser.getId(), testProjectId
                );
                assertTrue(lockedTask.isPresent(), "Owning AgentTask must be locked before cleanup");

                // 3. Invoke the new cleanup operation in the same transaction
                return leaseService.releaseHeldTaskLeases(testProjectId, cleanupTaskId);
            });

            assertNotNull(releasedCount);
            assertEquals(3, releasedCount.intValue(), "Must release exactly 3 matching HELD leases");

            // 4. Verify all matching rows become RELEASED
            for (String path : unsortedPaths) {
                String canonical = ProjectFileLeaseService.canonicalizePath(path);
                ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonical).orElseThrow();
                assertEquals(ProjectFileLease.STATE_RELEASED, lease.getState(), "Matching lease must be RELEASED: " + canonical);

                // 5. Verify fencing tokens are unchanged
                assertEquals(initialTokens.get(canonical), lease.getFencingToken(), "Fencing token must be unchanged: " + canonical);

                // 6. Verify expiry/update timestamps follow existing release semantics and PostgreSQL time
                assertNotNull(lease.getUpdatedAt());
                assertTrue(!lease.getUpdatedAt().isBefore(beforeCleanupTime), "UpdatedAt must be at or after PostgreSQL beforeCleanupTime");
                assertEquals(initialAcquiredAt.get(canonical), lease.getAcquiredAt(), "AcquiredAt must remain untouched");
                assertNotNull(lease.getLeaseExpiresAt(), "Lease expiry timestamp must be preserved according to release semantics");
            }

            // 7. Verify rows belonging to another task or project remain untouched
            String otherCanonical = ProjectFileLeaseService.canonicalizePath(otherPath);
            ProjectFileLease otherLease = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, otherCanonical).orElseThrow();
            assertEquals(ProjectFileLease.STATE_HELD, otherLease.getState(), "Other task lease must remain HELD");
            assertEquals(otherTaskId, otherLease.getTaskId());
            assertEquals(otherInitialToken, otherLease.getFencingToken());
        } finally {
            try {
                taskRepository.delete(cleanupTask);
            } catch (Exception ignored) {}
            try {
                taskRepository.delete(otherTask);
            } catch (Exception ignored) {}
        }
    }

    @Test
    void testDeterministicTaskFileLeaseCleanup_RequiresActiveTransaction() {
        // 8. Verify the cleanup method cannot run without an existing transaction
        org.springframework.transaction.IllegalTransactionStateException ex = assertThrows(
                org.springframework.transaction.IllegalTransactionStateException.class,
                () -> leaseService.releaseHeldTaskLeases(testProjectId, TEST_TASK_ID),
                "Cleanup method must fail with IllegalTransactionStateException when called without an existing transaction"
        );
        assertTrue(ex.getMessage().contains("No existing transaction found for transaction marked with propagation 'mandatory'"));
    }

    @Test
    void testDeterministicTaskFileLeaseCleanup_FailureRollsBackAllChanges() {
        // 9. Verify a failure rolls back all cleanup changes
        String rollbackTaskId = "task-rollback-" + System.currentTimeMillis();
        AgentTask rollbackTask = new AgentTask();
        rollbackTask.setTaskId(rollbackTaskId);
        rollbackTask.setUser(testUser);
        rollbackTask.setProject(testProject);
        rollbackTask.setGoal("Test cleanup rollback");
        rollbackTask.setStatus("running");
        rollbackTask.setWorkerId(TEST_WORKER_ID);
        rollbackTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        rollbackTask.setCreatedAt(Instant.now());
        rollbackTask.setUpdatedAt(Instant.now());
        rollbackTask = taskRepository.save(rollbackTask);

        String path1 = "cleanup/rollback_1_" + System.currentTimeMillis() + ".txt";
        String path2 = "cleanup/rollback_2_" + System.currentTimeMillis() + ".txt";

        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                rollbackTaskId, TEST_WORKER_ID, List.of(path1, path2), 60
        );
        FileLeaseResponse acquireResp = leaseService.acquireLeases(testUser, testProjectId, acquireReq);
        assertTrue(acquireResp.success());

        String canon1 = ProjectFileLeaseService.canonicalizePath(path1);
        String canon2 = ProjectFileLeaseService.canonicalizePath(path2);

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThrows(RuntimeException.class, () -> {
            tx.execute(status -> {
                taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                        rollbackTaskId, testUser.getId(), testProjectId
                ).orElseThrow();

                int count = leaseService.releaseHeldTaskLeases(testProjectId, rollbackTaskId);
                assertEquals(2, count);

                // Simulate transaction failure to trigger rollback
                throw new RuntimeException("Simulated transaction failure to test cleanup rollback");
            });
        });

        // Verify after rollback that both rows remain HELD
        ProjectFileLease l1 = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canon1).orElseThrow();
        ProjectFileLease l2 = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canon2).orElseThrow();

        assertEquals(ProjectFileLease.STATE_HELD, l1.getState(), "Row 1 must remain HELD after rollback");
        assertEquals(ProjectFileLease.STATE_HELD, l2.getState(), "Row 2 must remain HELD after rollback");
        assertEquals(rollbackTaskId, l1.getTaskId());
        assertEquals(rollbackTaskId, l2.getTaskId());

        try {
            taskRepository.delete(rollbackTask);
        } catch (Exception ignored) {}
    }

    @Test
    void testFindHeldByProjectIdAndTaskIdForUpdate_LocksInDeterministicCanonicalOrder() {
        String orderTaskId = "task-order-" + System.currentTimeMillis();
        AgentTask orderTask = new AgentTask();
        orderTask.setTaskId(orderTaskId);
        orderTask.setUser(testUser);
        orderTask.setProject(testProject);
        orderTask.setGoal("Test deterministic canonical ordering");
        orderTask.setStatus("running");
        orderTask.setWorkerId(TEST_WORKER_ID);
        orderTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        orderTask.setCreatedAt(Instant.now());
        orderTask.setUpdatedAt(Instant.now());
        orderTask = taskRepository.save(orderTask);

        // Supply paths in reverse alphabetical order
        String pathZ = "order/z_" + System.currentTimeMillis() + ".txt";
        String pathM = "order/m_" + System.currentTimeMillis() + ".txt";
        String pathA = "order/a_" + System.currentTimeMillis() + ".txt";

        leaseService.acquireLeases(testUser, testProjectId, new FileLeaseAcquireRequest(
                orderTaskId, TEST_WORKER_ID, List.of(pathZ, pathM, pathA), 60
        ));

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        tx.execute(status -> {
            List<ProjectFileLease> held = leaseRepository.findHeldByProjectIdAndTaskIdForUpdate(testProjectId, orderTaskId);
            assertEquals(3, held.size());

            // Verify strictly ascending order by canonicalRelativePath
            for (int i = 0; i < held.size() - 1; i++) {
                String curr = held.get(i).getCanonicalRelativePath();
                String next = held.get(i + 1).getCanonicalRelativePath();
                assertTrue(curr.compareTo(next) < 0,
                        "Rows must be ordered ASC by canonical relative path: " + curr + " vs " + next);
            }
            return null;
        });

        try {
            taskRepository.delete(orderTask);
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // STEP 4B: AGENTTASK LIFECYCLE ATOMIC CLEANUP POSTGRES INTEGRATION TESTS
    // =========================================================================

    @Test
    void testAtomicTaskCompletionAndCancellationReleaseFileLeases_Postgres() {
        // 1. Completion path
        String compTaskId = "task-comp-" + System.currentTimeMillis();
        AgentTask compTask = new AgentTask();
        compTask.setTaskId(compTaskId);
        compTask.setUser(testUser);
        compTask.setProject(testProject);
        compTask.setGoal("Test atomic completion and lease release");
        compTask.setStatus("running");
        compTask.setWorkerId(TEST_WORKER_ID);
        compTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        compTask.setCreatedAt(Instant.now());
        compTask.setUpdatedAt(Instant.now());
        taskRepository.save(compTask);

        String pathComp1 = "atomic/comp_1_" + System.currentTimeMillis() + ".txt";
        String pathComp2 = "atomic/comp_2_" + System.currentTimeMillis() + ".txt";

        FileLeaseResponse acqResp = leaseService.acquireLeases(testUser, testProjectId,
                new FileLeaseAcquireRequest(compTaskId, TEST_WORKER_ID, List.of(pathComp1, pathComp2), 60));
        assertTrue(acqResp.success());

        // Invoke finishWorkerTask via transactional service proxy
        Map<String, Object> finishResult = agentTaskService.finishWorkerTask(testUser, compTaskId, TEST_WORKER_ID, "completed");
        assertTrue((Boolean) finishResult.get("ok"));
        assertEquals("completed", finishResult.get("status"));

        // Verify task state in database
        AgentTask reloadedComp = taskRepository.findByTaskIdAndUser_Id(compTaskId, testUser.getId()).orElseThrow();
        assertEquals("completed", reloadedComp.getStatus());
        assertNull(reloadedComp.getWorkerId());
        assertNull(reloadedComp.getLeaseExpiresAt());

        // Verify file lease rows in database are both RELEASED
        String canonComp1 = ProjectFileLeaseService.canonicalizePath(pathComp1);
        String canonComp2 = ProjectFileLeaseService.canonicalizePath(pathComp2);
        ProjectFileLease lComp1 = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonComp1).orElseThrow();
        ProjectFileLease lComp2 = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonComp2).orElseThrow();
        assertEquals(ProjectFileLease.STATE_RELEASED, lComp1.getState());
        assertEquals(ProjectFileLease.STATE_RELEASED, lComp2.getState());
        assertEquals(1L, lComp1.getFencingToken());
        assertEquals(1L, lComp2.getFencingToken());

        // 2. Cancellation path
        String cancelTaskId = "task-cancel-" + System.currentTimeMillis();
        AgentTask cancelTask = new AgentTask();
        cancelTask.setTaskId(cancelTaskId);
        cancelTask.setUser(testUser);
        cancelTask.setProject(testProject);
        cancelTask.setGoal("Test atomic cancellation and lease release");
        cancelTask.setStatus("running");
        cancelTask.setWorkerId(TEST_WORKER_ID);
        cancelTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        cancelTask.setCreatedAt(Instant.now());
        cancelTask.setUpdatedAt(Instant.now());
        taskRepository.save(cancelTask);

        String pathCancel = "atomic/cancel_" + System.currentTimeMillis() + ".txt";
        leaseService.acquireLeases(testUser, testProjectId,
                new FileLeaseAcquireRequest(cancelTaskId, TEST_WORKER_ID, List.of(pathCancel), 60));

        // Invoke finishTask ("cancelled")
        Map<String, Object> cancelResult = agentTaskService.finishTask(testUser, cancelTaskId, "cancelled");
        assertTrue((Boolean) cancelResult.get("ok"));
        assertEquals("cancelled", cancelResult.get("status"));

        AgentTask reloadedCancel = taskRepository.findByTaskIdAndUser_Id(cancelTaskId, testUser.getId()).orElseThrow();
        assertEquals("cancelled", reloadedCancel.getStatus());
        assertNull(reloadedCancel.getWorkerId());

        String canonCancel = ProjectFileLeaseService.canonicalizePath(pathCancel);
        ProjectFileLease lCancel = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonCancel).orElseThrow();
        assertEquals(ProjectFileLease.STATE_RELEASED, lCancel.getState());

        try {
            taskRepository.delete(compTask);
            taskRepository.delete(cancelTask);
        } catch (Exception ignored) {}
    }

    @Test
    void testAtomicRollbackWhenTaskTransitionFails_Postgres() {
        String rbTaskId = "task-rb-trans-" + System.currentTimeMillis();
        AgentTask rbTask = new AgentTask();
        rbTask.setTaskId(rbTaskId);
        rbTask.setUser(testUser);
        rbTask.setProject(testProject);
        rbTask.setGoal("Test rollback on failure");
        rbTask.setStatus("running");
        rbTask.setWorkerId(TEST_WORKER_ID);
        rbTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        rbTask.setCreatedAt(Instant.now());
        rbTask.setUpdatedAt(Instant.now());
        taskRepository.save(rbTask);

        String pathRb = "atomic/rb_" + System.currentTimeMillis() + ".txt";
        leaseService.acquireLeases(testUser, testProjectId,
                new FileLeaseAcquireRequest(rbTaskId, TEST_WORKER_ID, List.of(pathRb), 60));

        String canonRb = ProjectFileLeaseService.canonicalizePath(pathRb);

        // Run inside an explicit outer transaction to simulate a transactional failure
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThrows(RuntimeException.class, () -> {
            tx.execute(status -> {
                // Perform finishWorkerTask which calls releaseHeldTaskLeases
                agentTaskService.finishWorkerTask(testUser, rbTaskId, TEST_WORKER_ID, "completed");

                // Simulate transaction failure after cleanup call to verify atomicity rollback
                throw new RuntimeException("Simulated transaction failure to verify atomicity rollback");
            });
        });

        // After rollback, verify task is STILL running with TEST_WORKER_ID, and file lease is STILL HELD
        AgentTask reloaded = taskRepository.findByTaskIdAndUser_Id(rbTaskId, testUser.getId()).orElseThrow();
        assertEquals("running", reloaded.getStatus(), "Task status must remain 'running' after rollback");
        assertEquals(TEST_WORKER_ID, reloaded.getWorkerId(), "Worker ID must remain assigned after rollback");
        assertNotNull(reloaded.getLeaseExpiresAt());

        ProjectFileLease leaseAfterRollback = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonRb).orElseThrow();
        assertEquals(ProjectFileLease.STATE_HELD, leaseAfterRollback.getState(), "Lease must remain HELD after rollback");
        assertEquals(rbTaskId, leaseAfterRollback.getTaskId());

        try {
            taskRepository.delete(rbTask);
        } catch (Exception ignored) {}
    }

    @Test
    void testExpiredTaskReassignmentReleasesPreviousWorkerLeasesAndAllowsNewWorker_Postgres() {
        User claimUser = userRepository.findByEmail("reassign_tester@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Reassign Tester");
            u.setEmail("reassign_tester@aiforge.com");
            u.setPassword("encodedPassword123");
            return userRepository.save(u);
        });

        Project claimProject = projectRepository.findByProjectPathAndUserEmail("C:/test/reassign_pg", claimUser.getEmail())
                .orElseGet(() -> {
                    Project p = new Project();
                    p.setName("Reassign Project");
                    p.setProjectPath("C:/test/reassign_pg");
                    p.setUserEmail(claimUser.getEmail());
                    p.setCreatedAt(java.time.LocalDateTime.now());
                    return projectRepository.save(p);
                });
        Long claimProjectId = claimProject.getId();

        taskRepository.findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                claimUser.getId(), List.of("queued", "running", "paused", "waiting_user", "completed", "failed", "cancelled")
        ).forEach(t -> {
            try { taskRepository.delete(t); } catch (Exception ignored) {}
        });

        String reassignTaskId = "task-reassign-" + System.currentTimeMillis();
        String oldWorker = "worker-old-" + System.currentTimeMillis();
        String newWorker = "worker-new-" + System.currentTimeMillis();

        AgentTask reassignTask = new AgentTask();
        reassignTask.setTaskId(reassignTaskId);
        reassignTask.setUser(claimUser);
        reassignTask.setProject(claimProject);
        reassignTask.setGoal("Test expired task reassignment");
        reassignTask.setStatus("running");
        reassignTask.setWorkerId(oldWorker);
        // Expired in the past!
        reassignTask.setLeaseExpiresAt(Instant.now().minusSeconds(10));
        reassignTask.setCreatedAt(Instant.now());
        reassignTask.setUpdatedAt(Instant.now());
        taskRepository.save(reassignTask);

        String reassignPath = "reassign/file_" + System.currentTimeMillis() + ".txt";
        String canonPath = ProjectFileLeaseService.canonicalizePath(reassignPath);

        // Pre-insert and set up the old worker's lease as HELD with token 1
        leaseRepository.insertEmptyRowIfMissing(claimProjectId, canonPath);
        ProjectFileLease oldLease = leaseRepository.findByProjectIdAndCanonicalRelativePath(claimProjectId, canonPath).orElseThrow();
        oldLease.setState(ProjectFileLease.STATE_HELD);
        oldLease.setTaskId(reassignTaskId);
        oldLease.setWorkerId(oldWorker);
        oldLease.setFencingToken(1L);
        oldLease.setLeaseExpiresAt(Instant.now().minusSeconds(10));
        leaseRepository.save(oldLease);

        // Now call claimNextTask with newWorker
        Map<String, Object> claimResult = agentTaskService.claimNextTask(claimUser, newWorker, 60);
        assertTrue((Boolean) claimResult.get("ok"));
        assertEquals("claimed", claimResult.get("status"));

        // Verify task is now assigned to newWorker
        AgentTask reloadedTask = taskRepository.findByTaskIdAndUser_Id(reassignTaskId, claimUser.getId()).orElseThrow();
        assertEquals(newWorker, reloadedTask.getWorkerId());
        assertEquals("running", reloadedTask.getStatus());
        assertTrue(reloadedTask.getLeaseExpiresAt().isAfter(Instant.now()));

        // Verify the old file lease was atomically transitioned to RELEASED in the same transaction
        ProjectFileLease releasedLease = leaseRepository.findByProjectIdAndCanonicalRelativePath(claimProjectId, canonPath).orElseThrow();
        assertEquals(ProjectFileLease.STATE_RELEASED, releasedLease.getState());
        assertEquals(1L, releasedLease.getFencingToken(), "Fencing token must be preserved on release");

        // Requirement 4: The new worker can now acquire the released file with a fencing token greater than old token (token 2)
        FileLeaseAcquireRequest acqReq = new FileLeaseAcquireRequest(reassignTaskId, newWorker, List.of(reassignPath), 60);
        FileLeaseResponse acqResp = leaseService.acquireLeases(claimUser, claimProjectId, acqReq);
        assertTrue(acqResp.success());
        assertEquals(1, acqResp.leases().size());
        assertEquals(2L, acqResp.leases().get(0).fencingToken(), "New worker fencing token must be 2 (> 1)");

        ProjectFileLease newlyHeld = leaseRepository.findByProjectIdAndCanonicalRelativePath(claimProjectId, canonPath).orElseThrow();
        assertEquals(ProjectFileLease.STATE_HELD, newlyHeld.getState());
        assertEquals(newWorker, newlyHeld.getWorkerId());
        assertEquals(2L, newlyHeld.getFencingToken());

        try {
            taskRepository.delete(reassignTask);
        } catch (Exception ignored) {}
    }

    @Test
    void testValidSameWorkerContinuationDoesNotReleaseLeases_Postgres() {
        User contUser = userRepository.findByEmail("cont_tester@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Cont Tester");
            u.setEmail("cont_tester@aiforge.com");
            u.setPassword("encodedPassword123");
            return userRepository.save(u);
        });

        Project contProject = projectRepository.findByProjectPathAndUserEmail("C:/test/cont_pg", contUser.getEmail())
                .orElseGet(() -> {
                    Project p = new Project();
                    p.setName("Cont Project");
                    p.setProjectPath("C:/test/cont_pg");
                    p.setUserEmail(contUser.getEmail());
                    p.setCreatedAt(java.time.LocalDateTime.now());
                    return projectRepository.save(p);
                });
        Long contProjectId = contProject.getId();

        taskRepository.findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
                contUser.getId(), List.of("queued", "running", "paused", "waiting_user", "completed", "failed", "cancelled")
        ).forEach(t -> {
            try { taskRepository.delete(t); } catch (Exception ignored) {}
        });

        String sameTaskId = "task-same-" + System.currentTimeMillis();
        String sameWorker = "worker-same-" + System.currentTimeMillis();

        AgentTask sameTask = new AgentTask();
        sameTask.setTaskId(sameTaskId);
        sameTask.setUser(contUser);
        sameTask.setProject(contProject);
        sameTask.setGoal("Test same worker valid continuation");
        sameTask.setStatus("running");
        sameTask.setWorkerId(sameWorker);
        sameTask.setLeaseExpiresAt(Instant.now().plusSeconds(120));
        sameTask.setCreatedAt(Instant.now());
        sameTask.setUpdatedAt(Instant.now());
        taskRepository.save(sameTask);

        String samePath = "same_worker/file_" + System.currentTimeMillis() + ".txt";
        String canonPath = ProjectFileLeaseService.canonicalizePath(samePath);

        leaseService.acquireLeases(contUser, contProjectId,
                new FileLeaseAcquireRequest(sameTaskId, sameWorker, List.of(samePath), 60));

        ProjectFileLease initialLease = leaseRepository.findByProjectIdAndCanonicalRelativePath(contProjectId, canonPath).orElseThrow();
        assertEquals(ProjectFileLease.STATE_HELD, initialLease.getState());
        assertEquals(1L, initialLease.getFencingToken());

        // Call claimNextTask for the SAME worker with STILL-VALID lease
        Map<String, Object> claimResult = agentTaskService.claimNextTask(contUser, sameWorker, 60);
        assertTrue((Boolean) claimResult.get("ok"));
        assertEquals("lease_renewed", claimResult.get("status"));

        // Verify the file lease remains HELD and untouched
        ProjectFileLease afterRenewal = leaseRepository.findByProjectIdAndCanonicalRelativePath(contProjectId, canonPath).orElseThrow();
        assertEquals(ProjectFileLease.STATE_HELD, afterRenewal.getState(), "Lease must NOT be released on valid same-worker renewal");
        assertEquals(1L, afterRenewal.getFencingToken());
        assertEquals(sameWorker, afterRenewal.getWorkerId());

        try {
            taskRepository.delete(sameTask);
        } catch (Exception ignored) {}
    }

    @Test
    void testFileLeasesBelongingToOtherTasksAndProjectsUntouched_Postgres() {
        String taskAId = "task-A-" + System.currentTimeMillis();
        String taskBId = "task-B-" + System.currentTimeMillis();
        String workerA = "worker-A-" + System.currentTimeMillis();
        String workerB = "worker-B-" + System.currentTimeMillis();

        AgentTask taskA = new AgentTask();
        taskA.setTaskId(taskAId);
        taskA.setUser(testUser);
        taskA.setProject(testProject);
        taskA.setGoal("Task A");
        taskA.setStatus("running");
        taskA.setWorkerId(workerA);
        taskA.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskA.setCreatedAt(Instant.now());
        taskA.setUpdatedAt(Instant.now());
        taskRepository.save(taskA);

        AgentTask taskB = new AgentTask();
        taskB.setTaskId(taskBId);
        taskB.setUser(testUser);
        taskB.setProject(testProject);
        taskB.setGoal("Task B");
        taskB.setStatus("running");
        taskB.setWorkerId(workerB);
        taskB.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskB.setCreatedAt(Instant.now());
        taskB.setUpdatedAt(Instant.now());
        taskRepository.save(taskB);

        String pathA = "isolation/taskA_" + System.currentTimeMillis() + ".txt";
        String pathB = "isolation/taskB_" + System.currentTimeMillis() + ".txt";

        leaseService.acquireLeases(testUser, testProjectId, new FileLeaseAcquireRequest(taskAId, workerA, List.of(pathA), 60));
        leaseService.acquireLeases(testUser, testProjectId, new FileLeaseAcquireRequest(taskBId, workerB, List.of(pathB), 60));

        String canonA = ProjectFileLeaseService.canonicalizePath(pathA);
        String canonB = ProjectFileLeaseService.canonicalizePath(pathB);

        // Finish Task A
        agentTaskService.finishWorkerTask(testUser, taskAId, workerA, "completed");

        // Verify Task A's lease is RELEASED
        ProjectFileLease leaseA = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonA).orElseThrow();
        assertEquals(ProjectFileLease.STATE_RELEASED, leaseA.getState());

        // Verify Task B's lease is STRICTLY UNTOUCHED (still HELD by taskB and workerB)
        ProjectFileLease leaseB = leaseRepository.findByProjectIdAndCanonicalRelativePath(testProjectId, canonB).orElseThrow();
        assertEquals(ProjectFileLease.STATE_HELD, leaseB.getState(), "Task B's lease must remain HELD");
        assertEquals(taskBId, leaseB.getTaskId());
        assertEquals(workerB, leaseB.getWorkerId());
        assertEquals(1L, leaseB.getFencingToken());

        try {
            taskRepository.delete(taskA);
            taskRepository.delete(taskB);
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // STAGE 5B.1: GUARDED WRITER & ROW LOCKING POSTGRESQL INTEGRATION TESTS
    // =========================================================================

    @Test
    void testActualDatabaseRowLockingAndFencingBehavior_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_fencing_");
        Project project = new Project();
        project.setName("PG Fencing Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String taskId = "task-fencing-" + System.currentTimeMillis();
        String workerId = "worker-fencing-" + System.currentTimeMillis();

        AgentTask task = new AgentTask();
        task.setTaskId(taskId);
        task.setUser(testUser);
        task.setProject(project);
        task.setGoal("Fencing test task");
        task.setStatus("running");
        task.setWorkerId(workerId);
        task.setLeaseExpiresAt(Instant.now().plusSeconds(300));
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);

        String relPath = "code/main.java";
        Path targetFile = tempDir.resolve("code/main.java");
        Files.createDirectories(targetFile.getParent());
        Files.writeString(targetFile, "initial content");

        // 1. Task acquires lease with token = 1
        FileLeaseResponse acqResp = leaseService.acquireLeases(
                testUser,
                pId,
                new FileLeaseAcquireRequest(taskId, workerId, List.of(relPath), 60)
        );
        assertEquals(1, acqResp.leases().size());
        assertEquals(1L, acqResp.leases().get(0).fencingToken());

        // 2. Autonomous write with matching token = 1 succeeds
        GuardedProjectFileWriterService.SingleWriteRequest autoWriteReq =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        testUser,
                        pId,
                        taskId,
                        workerId,
                        GuardedProjectFileWriterService.FileWriteItem.ofWrite(relPath, "v1 by worker", 1L)
                );
        PhysicalFileWriteTransactionExecutor.WriteResultItem autoResult =
                guardedWriterService.executeWrite(autoWriteReq);

        assertEquals("code/main.java", autoResult.canonicalPath());
        assertEquals(1L, autoResult.resultingFencingToken());
        assertEquals("v1 by worker", Files.readString(targetFile));

        // 3. Interactive write rejected with 409 CONFLICT while autonomous lease is active
        GuardedProjectFileWriterService.SingleWriteRequest interactiveReq =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        testUser,
                        pId,
                        null,
                        null,
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite(relPath, "v2 by user")
                );

        ResponseStatusException conflictEx = assertThrows(ResponseStatusException.class, () ->
                guardedWriterService.executeWrite(interactiveReq)
        );
        assertEquals(HttpStatus.CONFLICT, conflictEx.getStatusCode());
        assertEquals("v1 by worker", Files.readString(targetFile)); // Disk unchanged

        // 4. Force lease expiry in PostgreSQL
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE project_file_leases SET lease_expires_at = NOW() - INTERVAL '10 seconds' WHERE project_id = ? AND canonical_relative_path = ?"
             )) {
            ps.setLong(1, pId);
            ps.setString(2, "code/main.java");
            ps.executeUpdate();
        }

        // 5. Interactive write on expired lease succeeds and advances fencing token to 2
        PhysicalFileWriteTransactionExecutor.WriteResultItem interactiveResult =
                guardedWriterService.executeWrite(interactiveReq);

        assertEquals(2L, interactiveResult.resultingFencingToken());
        assertEquals("v2 by user", Files.readString(targetFile));

        // 6. Verify in DB
        ProjectFileLease dbLease = leaseRepository.findByProjectIdAndCanonicalRelativePath(pId, "code/main.java").orElseThrow();
        assertEquals(2L, dbLease.getFencingToken());
        assertEquals(ProjectFileLease.STATE_RELEASED, dbLease.getState());

        try { taskRepository.delete(task); } catch (Exception ignored) {}
    }

    @Test
    void testStaleTokenRejectionAfterNewerTokenIssued_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_stale_");
        Project project = new Project();
        project.setName("PG Stale Token Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String taskId = "task-stale-" + System.currentTimeMillis();
        String workerId = "worker-stale-" + System.currentTimeMillis();

        AgentTask task = new AgentTask();
        task.setTaskId(taskId);
        task.setUser(testUser);
        task.setProject(project);
        task.setGoal("Stale token test task");
        task.setStatus("running");
        task.setWorkerId(workerId);
        task.setLeaseExpiresAt(Instant.now().plusSeconds(300));
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);

        String relPath = "service/app.java";
        Path targetFile = tempDir.resolve("service/app.java");
        Files.createDirectories(targetFile.getParent());
        Files.writeString(targetFile, "original code");

        // Worker acquires lease (token = 1)
        leaseService.acquireLeases(testUser, pId, new FileLeaseAcquireRequest(taskId, workerId, List.of(relPath), 60));

        // Expire lease in DB so user can edit
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE project_file_leases SET lease_expires_at = NOW() - INTERVAL '5 seconds' WHERE project_id = ? AND canonical_relative_path = ?"
             )) {
            ps.setLong(1, pId);
            ps.setString(2, "service/app.java");
            ps.executeUpdate();
        }

        // User performs interactive edit -> advances token to 2
        guardedWriterService.executeWrite(new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser, pId, null, null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite(relPath, "user edit")
        ));
        assertEquals("user edit", Files.readString(targetFile));

        // Stale worker tries to write with its old token = 1
        GuardedProjectFileWriterService.SingleWriteRequest staleWorkerReq =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        testUser, pId, taskId, workerId,
                        GuardedProjectFileWriterService.FileWriteItem.ofWrite(relPath, "stale zombie overwrite", 1L)
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                guardedWriterService.executeWrite(staleWorkerReq)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("fencing token") || ex.getReason().contains("not HELD"));
        assertEquals("user edit", Files.readString(targetFile)); // Disk protected

        try { taskRepository.delete(task); } catch (Exception ignored) {}
    }

    @Test
    void testInteractiveAutonomousSerializationOnSameFileLeaseRow_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_serial_");
        Project project = new Project();
        project.setName("PG Serial Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "concurrent/data.java";
        Path targetFile = tempDir.resolve("concurrent/data.java");
        Files.createDirectories(targetFile.getParent());
        Files.writeString(targetFile, "start");

        // Ensure row exists
        leaseRepository.insertEmptyRowIfMissing(pId, relPath);

        CountDownLatch tx1HoldingLock = new CountDownLatch(1);
        CountDownLatch tx2Attempted = new CountDownLatch(1);
        CountDownLatch tx1CanCommit = new CountDownLatch(1);
        AtomicBoolean tx2Completed = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(2);

        // Transaction 1: Acquires FOR UPDATE lock on the row and holds it
        Future<?> tx1Future = pool.submit(() -> {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tt.execute(status -> {
                leaseRepository.findByProjectIdAndCanonicalPathForUpdate(pId, relPath);
                tx1HoldingLock.countDown();
                try {
                    assertTrue(tx1CanCommit.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            });
        });

        assertTrue(tx1HoldingLock.await(3, TimeUnit.SECONDS));

        // Transaction 2: Attempts to execute write on that same row; should block in PostgreSQL until Tx1 commits
        Future<?> tx2Future = pool.submit(() -> {
            tx2Attempted.countDown();
            writerExecutor.executeWriteInTransaction(new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                    testUser,
                    pId,
                    tempDir,
                    null,
                    null,
                    List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                            relPath,
                            PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                            "tx2 updated".getBytes(),
                            null
                    ))
            ));
            tx2Completed.set(true);
        });

        assertTrue(tx2Attempted.await(3, TimeUnit.SECONDS));
        Thread.sleep(300); // Give Tx2 time to block on the row lock

        // Tx2 must NOT have completed yet because Tx1 holds the row lock
        assertFalse(tx2Completed.get(), "Tx2 must be blocked waiting on Tx1 row lock");

        // Release Tx1
        tx1CanCommit.countDown();
        tx1Future.get(5, TimeUnit.SECONDS);

        // Tx2 now finishes
        tx2Future.get(5, TimeUnit.SECONDS);
        assertTrue(tx2Completed.get(), "Tx2 must complete after Tx1 releases row lock");
        assertEquals("tx2 updated", Files.readString(targetFile));

        pool.shutdownNow();
    }

    @Test
    void testMultiFileValidationFailureLeavesAllTargetsUntouched_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_batch_fail_");
        Project project = new Project();
        project.setName("PG Batch Fail Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String taskId = "task-batch-pg-" + System.currentTimeMillis();
        String workerId = "worker-batch-pg-" + System.currentTimeMillis();

        AgentTask task = new AgentTask();
        task.setTaskId(taskId);
        task.setUser(testUser);
        task.setProject(project);
        task.setGoal("Batch fail test task");
        task.setStatus("running");
        task.setWorkerId(workerId);
        task.setLeaseExpiresAt(Instant.now().plusSeconds(300));
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);

        Path fileA = tempDir.resolve("fa.java");
        Files.writeString(fileA, "originalA");
        Path fileB = tempDir.resolve("fb.java");
        Files.writeString(fileB, "originalB");

        // Lease A acquired legitimately
        leaseService.acquireLeases(testUser, pId, new FileLeaseAcquireRequest(taskId, workerId, List.of("fa.java"), 60));

        // Lease B acquired by ANOTHER task
        String taskOtherId = "task-other-" + System.currentTimeMillis();
        AgentTask taskOther = new AgentTask();
        taskOther.setTaskId(taskOtherId);
        taskOther.setUser(testUser);
        taskOther.setProject(project);
        taskOther.setGoal("Other task");
        taskOther.setStatus("running");
        taskOther.setWorkerId("other-worker");
        taskOther.setLeaseExpiresAt(Instant.now().plusSeconds(300));
        taskOther.setCreatedAt(Instant.now());
        taskOther.setUpdatedAt(Instant.now());
        taskRepository.save(taskOther);

        leaseService.acquireLeases(testUser, pId, new FileLeaseAcquireRequest(taskOtherId, "other-worker", List.of("fb.java"), 60));

        // Task attempts batch write on fa.java (owned) and fb.java (owned by taskOther)
        GuardedProjectFileWriterService.BatchWriteRequest batchReq =
                new GuardedProjectFileWriterService.BatchWriteRequest(
                        testUser,
                        pId,
                        taskId,
                        workerId,
                        List.of(
                                GuardedProjectFileWriterService.FileWriteItem.ofWrite("fa.java", "newA", 1L),
                                GuardedProjectFileWriterService.FileWriteItem.ofWrite("fb.java", "newB", 1L)
                        )
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                guardedWriterService.executeBatchWrite(batchReq)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());

        // Verify zero files mutated on disk
        assertEquals("originalA", Files.readString(fileA));
        assertEquals("originalB", Files.readString(fileB));

        try {
            taskRepository.delete(task);
            taskRepository.delete(taskOther);
        } catch (Exception ignored) {}
    }

    @Test
    void testTransactionRollbackAndRowLockReleaseBehavior_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_rollback_");
        Project project = new Project();
        project.setName("PG Rollback Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "rollback/test.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        Files.writeString(targetFile, "start");

        leaseRepository.insertEmptyRowIfMissing(pId, relPath);

        // Transaction 1 locks row, then throws exception to force rollback
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThrows(RuntimeException.class, () -> {
            tt.execute(status -> {
                leaseRepository.findByProjectIdAndCanonicalPathForUpdate(pId, relPath);
                throw new RuntimeException("Simulated transaction failure");
            });
        });

        // Transaction 2 should immediately acquire the lock without timeout because Tx1 rolled back and released lock
        tt.execute(status -> {
            Optional<ProjectFileLease> lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(pId, relPath);
            assertTrue(lease.isPresent());
            return null;
        });
    }

    @Test
    void testInteractiveSingleFileUpdateEndToEnd_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_interactive_update_");
        Project project = new Project();
        project.setName("PG Interactive Update Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/InteractiveApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class InteractiveApp { String apiKey = \"secret_key_12345\"; int count = 5; }";
        Files.writeString(targetFile, originalContent);

        // Edit changes count from 5 to 10 while secret was redacted
        SecretProtectionService secretService = new SecretProtectionService();
        String redacted = secretService.redactSecrets(originalContent);
        String proposedEdit = redacted.replace("count = 5", "count = 10");

        ProjectFileEditService.EditResult result = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                proposedEdit
        );

        assertNotNull(result);
        assertEquals(relPath, result.getFilePath());
        assertNotNull(result.getBackupId());
        assertTrue(result.getBackupId().endsWith(".bak"));

        // Verify target file has restored secret and updated code
        String updatedContent = Files.readString(targetFile);
        assertTrue(updatedContent.contains("secret_key_12345"), "Secret must be restored under lock");
        assertTrue(updatedContent.contains("count = 10"), "New code must be present");

        // Verify durable backup created in .aiforge-backups
        Path backupFile = tempDir.resolve(".aiforge-backups").resolve(result.getBackupId());
        assertTrue(Files.exists(backupFile), "Durable backup file must exist in .aiforge-backups");
        assertEquals(originalContent, Files.readString(backupFile), "Durable backup must have original unmodified content");
    }

    @Test
    void testInteractiveUpdateFailsWhenUserNotProjectOwner_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_interactive_unauth_");
        Project project = new Project();
        project.setName("PG Interactive Unauth Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/UnauthApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class UnauthApp {}";
        Files.writeString(targetFile, originalContent);

        User attacker = userRepository.findByEmail("attacker@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Attacker");
            u.setEmail("attacker@aiforge.com");
            u.setPassword("pass");
            return userRepository.save(u);
        });

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                projectFileEditService.updateFile(
                        attacker,
                        pId,
                        tempDir.toString(),
                        relPath,
                        "public class UnauthApp { int hacked = 1; }"
                )
        );

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        assertEquals(originalContent, Files.readString(targetFile), "Target file must remain untouched by non-owner");
    }

    @Test
    void testInteractiveUpdateBlockedByActiveAutonomousLease_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_interactive_conflict_");
        Project project = new Project();
        project.setName("PG Interactive Conflict Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/LeasedApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class LeasedApp { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        String taskId = "task-conflict-" + System.currentTimeMillis();
        String workerId = "worker-conflict-" + System.currentTimeMillis();

        AgentTask task = new AgentTask();
        task.setTaskId(taskId);
        task.setUser(testUser);
        task.setProject(project);
        task.setGoal("Active autonomous task");
        task.setStatus("running");
        task.setWorkerId(workerId);
        task.setLeaseExpiresAt(Instant.now().plusSeconds(300));
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);

        // Worker acquires unexpired autonomous lease
        FileLeaseResponse acqResp = leaseService.acquireLeases(
                testUser, pId, new FileLeaseAcquireRequest(taskId, workerId, List.of(relPath), 300)
        );
        assertEquals(1, acqResp.leases().size());

        // Attempt interactive update while autonomous lease is active
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                projectFileEditService.updateFile(
                        testUser,
                        pId,
                        tempDir.toString(),
                        relPath,
                        "public class LeasedApp { int v = 2; }"
                )
        );

        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertTrue(ex.getReason().contains("File is currently leased by autonomous task"));
        assertEquals(originalContent, Files.readString(targetFile), "Target file must not be modified during autonomous lease conflict");
    }

    // =========================================================
    // GUARDED INTERACTIVE ROLLBACK TESTS (STAGE 5B.2B)
    // =========================================================

    @Test
    void testGuardedInteractiveRollbackEndToEnd_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_interactive_rollback_");
        Project project = new Project();
        project.setName("PG Interactive Rollback Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/RollbackApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class RollbackApp { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        // 1. Perform initial forward guarded update
        ProjectFileEditService.EditResult forwardEdit = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class RollbackApp { int v = 2; }"
        );

        assertNotNull(forwardEdit);
        String forwardBackupId = forwardEdit.getBackupId();
        assertNotNull(forwardBackupId);
        String appliedHash = forwardEdit.getAppliedContentHash();
        assertNotNull(appliedHash, "Applied content hash must be returned from forward write");
        assertEquals(64, appliedHash.length());
        assertEquals("public class RollbackApp { int v = 2; }", Files.readString(targetFile));

        // 2. Perform guarded rollback using forwardBackupId and appliedHash
        ProjectFileEditService.EditResult rollbackResult = projectFileEditService.restoreBackup(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                forwardBackupId,
                appliedHash
        );

        assertNotNull(rollbackResult);
        assertEquals(relPath, rollbackResult.getFilePath());
        String recoveryBackupId = rollbackResult.getBackupId();
        assertNotNull(recoveryBackupId, "Recovery backup ID must be generated during rollback");
        assertNotNull(rollbackResult.getAppliedContentHash(), "Rollback result must include content hash of restored content");

        // 3. Verify target file has original content restored
        assertEquals(originalContent, Files.readString(targetFile), "Target file must be restored to original content");

        // 4. Verify forward backup file still exists on disk (not deleted)
        Path forwardBackupFile = tempDir.resolve(".aiforge-backups").resolve(forwardBackupId);
        assertTrue(Files.exists(forwardBackupFile), "Forward backup file must not be deleted");
        assertEquals(originalContent, Files.readString(forwardBackupFile));

        // 5. Verify recovery backup file captured pre-rollback target content
        Path recoveryBackupFile = tempDir.resolve(".aiforge-backups").resolve(recoveryBackupId);
        assertTrue(Files.exists(recoveryBackupFile), "Recovery backup file must exist in .aiforge-backups");
        assertEquals("public class RollbackApp { int v = 2; }", Files.readString(recoveryBackupFile));

        // 6. Verify lease fencing token in DB advanced
        String canonicalRelPath = ProjectFileSidecarLock.canonicalizePath(relPath);
        Optional<ProjectFileLease> leaseOpt = leaseRepository.findByProjectIdAndCanonicalRelativePath(pId, canonicalRelPath);
        assertTrue(leaseOpt.isPresent());
        assertTrue(leaseOpt.get().getFencingToken() >= 2L, "Fencing token must advance on restore");
    }

    @Test
    void testGuardedInteractiveRollbackBlockedByActiveAutonomousLease_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_rollback_conflict_");
        Project project = new Project();
        project.setName("PG Rollback Conflict Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/LeasedRollbackApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class LeasedRollbackApp { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        // Perform initial forward guarded update
        ProjectFileEditService.EditResult forwardEdit = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class LeasedRollbackApp { int v = 2; }"
        );
        String forwardBackupId = forwardEdit.getBackupId();

        // An autonomous task acquires lease on relPath
        String taskId = "task-conflict-rb-" + System.currentTimeMillis();
        String workerId = "worker-conflict-rb-" + System.currentTimeMillis();

        AgentTask task = new AgentTask();
        task.setTaskId(taskId);
        task.setUser(testUser);
        task.setProject(project);
        task.setGoal("Active autonomous task blocking rollback");
        task.setStatus("running");
        task.setWorkerId(workerId);
        task.setLeaseExpiresAt(Instant.now().plusSeconds(300));
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskRepository.save(task);

        FileLeaseResponse acqResp = leaseService.acquireLeases(
                testUser, pId, new FileLeaseAcquireRequest(taskId, workerId, List.of(relPath), 300)
        );
        assertEquals(1, acqResp.leases().size());

        // Attempt guarded rollback while autonomous lease is active
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                projectFileEditService.restoreBackup(
                        testUser,
                        pId,
                        tempDir.toString(),
                        relPath,
                        forwardBackupId,
                        forwardEdit.getAppliedContentHash()
                )
        );

        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertTrue(ex.getReason().contains("File is currently leased by autonomous task"));
        assertEquals("public class LeasedRollbackApp { int v = 2; }", Files.readString(targetFile),
                "Target file must not be modified when rollback is blocked by autonomous lease");

        try {
            taskRepository.delete(task);
        } catch (Exception ignored) {}
    }

    @Test
    void testGuardedInteractiveRollbackRejectsNonOwner_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_rollback_unauth_");
        Project project = new Project();
        project.setName("PG Rollback Unauth Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/UnauthRollbackApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class UnauthRollbackApp {}";
        Files.writeString(targetFile, originalContent);

        ProjectFileEditService.EditResult forwardEdit = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class UnauthRollbackApp { int v = 2; }"
        );
        String forwardBackupId = forwardEdit.getBackupId();

        User attacker = userRepository.findByEmail("attacker@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Attacker");
            u.setEmail("attacker@aiforge.com");
            u.setPassword("pass");
            return userRepository.save(u);
        });

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                projectFileEditService.restoreBackup(
                        attacker,
                        pId,
                        tempDir.toString(),
                        relPath,
                        forwardBackupId,
                        forwardEdit.getAppliedContentHash()
                )
        );

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        assertEquals("public class UnauthRollbackApp { int v = 2; }", Files.readString(targetFile),
                "Target file must not be modified by non-owner rollback attempt");
    }

    @Test
    void testGuardedInteractiveRollbackRejectsStaleHash_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_rollback_stale_");
        Project project = new Project();
        project.setName("PG Rollback Stale Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/StaleRollbackApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class StaleRollbackApp { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        // 1. Initial forward edit to v = 2
        ProjectFileEditService.EditResult forwardEdit = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class StaleRollbackApp { int v = 2; }"
        );
        String forwardBackupId = forwardEdit.getBackupId();
        String hashV2 = forwardEdit.getAppliedContentHash();
        assertNotNull(forwardBackupId);
        assertNotNull(hashV2);
        assertEquals("public class StaleRollbackApp { int v = 2; }", Files.readString(targetFile));

        // 2. Target file is modified out-of-band to v = 3
        String modifiedContent = "public class StaleRollbackApp { int v = 3; }";
        Files.writeString(targetFile, modifiedContent);

        Path backupDir = tempDir.resolve(".aiforge-backups");
        long backupCountBefore = Files.list(backupDir).count();

        // 3. Rollback attempted with stale hashV2
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                projectFileEditService.restoreBackup(
                        testUser,
                        pId,
                        tempDir.toString(),
                        relPath,
                        forwardBackupId,
                        hashV2
                )
        );

        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Target file content has changed since the edit was applied: expected hash "));

        // 4. Verify target file still has modified content v = 3
        assertEquals(modifiedContent, Files.readString(targetFile), "Target file must not be mutated on stale rollback");

        // 5. Verify original backup is intact
        Path originalBackupFile = backupDir.resolve(forwardBackupId);
        assertTrue(Files.exists(originalBackupFile), "Original backup file must not be deleted");
        assertEquals(originalContent, Files.readString(originalBackupFile));

        // 6. Verify NO recovery backup was created on conflict
        long backupCountAfter = Files.list(backupDir).count();
        assertEquals(backupCountBefore, backupCountAfter, "No recovery backup should be created on hash conflict");
    }

    @Test
    void testCooperatingGuardedWritesPreventStaleRollback_Postgres() throws Exception {
        Path tempDir = Files.createTempDirectory("pg_rollback_coop_");
        Project project = new Project();
        project.setName("PG Rollback Coop Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/CooperatingApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String contentV0 = "public class CooperatingApp { int v = 0; }";
        Files.writeString(targetFile, contentV0);

        // 1. Write 1: v0 -> v1
        ProjectFileEditService.EditResult edit1 = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class CooperatingApp { int v = 1; }"
        );
        String backup1 = edit1.getBackupId();
        String hash1 = edit1.getAppliedContentHash();
        assertNotNull(backup1);
        assertNotNull(hash1);

        // 2. Write 2: v1 -> v2
        ProjectFileEditService.EditResult edit2 = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class CooperatingApp { int v = 2; }"
        );
        String backup2 = edit2.getBackupId();
        String hash2 = edit2.getAppliedContentHash();
        assertNotNull(backup2);
        assertNotNull(hash2);
        assertNotEquals(hash1, hash2);
        assertEquals("public class CooperatingApp { int v = 2; }", Files.readString(targetFile));

        Path backupDir = tempDir.resolve(".aiforge-backups");
        long backupCountBefore = Files.list(backupDir).count();

        // 3. Stale rollback attempt: Try to roll back Write 1 using backup1 and hash1
        ResponseStatusException conflictEx = assertThrows(ResponseStatusException.class, () ->
                projectFileEditService.restoreBackup(
                        testUser,
                        pId,
                        tempDir.toString(),
                        relPath,
                        backup1,
                        hash1
                )
        );

        assertEquals(HttpStatus.CONFLICT, conflictEx.getStatusCode());
        assertTrue(conflictEx.getReason().contains("Target file content has changed since the edit was applied: expected hash "));

        // File remains at v2
        assertEquals("public class CooperatingApp { int v = 2; }", Files.readString(targetFile));
        assertEquals(backupCountBefore, Files.list(backupDir).count(), "No recovery backup created on failed stale rollback");

        // 4. Valid rollback of Write 2 using backup2 and hash2
        ProjectFileEditService.EditResult rollback2 = projectFileEditService.restoreBackup(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                backup2,
                hash2
        );

        assertNotNull(rollback2);
        // Target file is now restored to v1
        assertEquals("public class CooperatingApp { int v = 1; }", Files.readString(targetFile));

        // 5. Now that target file is at v1 (hash1), Write 1 CAN be rolled back using backup1 and hash1
        ProjectFileEditService.EditResult rollback1 = projectFileEditService.restoreBackup(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                backup1,
                hash1
        );

        assertNotNull(rollback1);
        // Target file is now restored to original v0
        assertEquals(contentV0, Files.readString(targetFile));
    }

    @Test
    void testGuardedManualRollbackEndpointEndToEnd_Postgres() throws Exception {
        assertNotNull(codeAgentController, "CodeAgentController must be available in Spring context");

        Path tempDir = Files.createTempDirectory("pg_manual_rb_ctrl_");
        Project project = new Project();
        project.setName("PG Manual Rollback Controller Project");
        project.setProjectPath(tempDir.toString());
        project.setUserEmail(TEST_USER_EMAIL);
        project.setCreatedAt(java.time.LocalDateTime.now());
        project = projectRepository.save(project);
        Long pId = project.getId();

        String relPath = "src/ManualRollbackCtrlApp.java";
        Path targetFile = tempDir.resolve(relPath);
        Files.createDirectories(targetFile.getParent());
        String originalContent = "public class ManualRollbackCtrlApp { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        // 1. Forward update creates backup and returns appliedContentHash
        ProjectFileEditService.EditResult forwardEdit = projectFileEditService.updateFile(
                testUser,
                pId,
                tempDir.toString(),
                relPath,
                "public class ManualRollbackCtrlApp { int v = 2; }"
        );
        String forwardBackupId = forwardEdit.getBackupId();
        String appliedHash = forwardEdit.getAppliedContentHash();
        assertNotNull(forwardBackupId);
        assertNotNull(appliedHash);
        assertEquals(64, appliedHash.length());

        // 2. Unauthenticated call is rejected with 401
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        com.aiforge.backend.controller.CodeAgentController.RollbackRequest req =
                new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                        pId, relPath, forwardBackupId, appliedHash
                );
        ResponseStatusException unauthEx = assertThrows(ResponseStatusException.class, () ->
                codeAgentController.rollback(req)
        );
        assertEquals(HttpStatus.UNAUTHORIZED, unauthEx.getStatusCode());

        // 3. Authenticate as owner
        org.springframework.security.core.Authentication auth =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        TEST_USER_EMAIL, "pass", java.util.List.of()
                );
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);

        try {
            // 4. Stale hash conflict rejected with 409
            String staleHash = "0000111122223333444455556666777788889999aaaabbbbccccddddeeeeffff";
            com.aiforge.backend.controller.CodeAgentController.RollbackRequest staleReq =
                    new com.aiforge.backend.controller.CodeAgentController.RollbackRequest(
                            pId, relPath, forwardBackupId, staleHash
                    );
            ResponseStatusException conflictEx = assertThrows(ResponseStatusException.class, () ->
                    codeAgentController.rollback(staleReq)
            );
            assertEquals(HttpStatus.CONFLICT, conflictEx.getStatusCode());
            assertEquals("public class ManualRollbackCtrlApp { int v = 2; }", Files.readString(targetFile),
                    "Target file must not be modified when stale hash is rejected");

            // 5. Valid manual rollback via controller succeeds
            String result = codeAgentController.rollback(req);
            assertEquals("Rollback successful", result);

            // 6. Target file restored to original content
            assertEquals(originalContent, Files.readString(targetFile));

            // 7. Original backup remains intact
            Path backupDir = tempDir.resolve(".aiforge-backups");
            Path origBackup = backupDir.resolve(forwardBackupId);
            assertTrue(Files.exists(origBackup));
            assertEquals(originalContent, Files.readString(origBackup));

            // 8. Non-owner call rejected (ProjectService throws ResourceNotFoundException -> HTTP 404)
            org.springframework.security.core.Authentication attackerAuth =
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            "attacker@aiforge.com", "pass", java.util.List.of()
                    );
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(attackerAuth);

            Exception nonOwnerEx = assertThrows(Exception.class, () ->
                    codeAgentController.rollback(req)
            );
            assertTrue(nonOwnerEx instanceof com.aiforge.backend.exception.ResourceNotFoundException
                    || (nonOwnerEx instanceof ResponseStatusException rse && rse.getStatusCode() == HttpStatus.NOT_FOUND),
                    "Non-owner rollback must be rejected with ResourceNotFoundException or 404 NOT_FOUND");
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
