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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final Logger log = LoggerFactory.getLogger(ProjectFileLeasePostgresIntegrationTest.class);

    private static final String TEST_USER_EMAIL = "postgres_tester@aiforge.com";
    private static final String TEST_TASK_ID = "task-pg-int-1";
    private static final String TEST_WORKER_ID = "worker-pg-node-1";

    @Autowired
    private ProjectFileLeaseService leaseService;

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
}
