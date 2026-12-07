package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.*;
import com.aiforge.backend.repository.*;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 49G-R8: Testcontainers PostgreSQL verification for guarded expired task reconciliation.
 */
@SpringBootTest
@ActiveProfiles("test")
class ExpiredTaskReconciliationPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("r8_reconcile", true);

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

    @Autowired private ExpiredTaskReconciliationService reconciliationService;
    @Autowired private AgentTaskService agentTaskService;
    @Autowired private AgentTaskRepository taskRepository;
    @Autowired private AgentTaskActionRepository actionRepository;
    @Autowired private ApprovalRequestRepository approvalRequestRepository;
    @Autowired private ProjectFileLeaseRepository fileLeaseRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private DataSource dataSource;

    private User testUser;
    private User otherUser;
    private Project testProject;

    @BeforeEach
    void setUp() {
        assertFalse(ISOLATED_DB.getJdbcUrl().contains("aiforge_vector"));
        DatabaseMigrationRunner.runMigrations(dataSource);
        approvalRequestRepository.deleteAll();
        actionRepository.deleteAll();
        taskRepository.deleteAll();

        testUser = userRepository.findByEmail("r8_tester@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("R8 Tester");
            u.setEmail("r8_tester@aiforge.com");
            u.setPassword("hashed-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        otherUser = userRepository.findByEmail("r8_other@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("R8 Other");
            u.setEmail("r8_other@aiforge.com");
            u.setPassword("hashed-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        testProject = new Project();
        testProject.setName("R8 Project " + System.nanoTime());
        testProject.setProjectPath("/tmp/r8_proj_" + System.nanoTime());
        testProject.setUserEmail(testUser.getEmail());
        testProject = projectRepository.save(testProject);
    }

    private AgentTask saveRunningTask(String id, Instant leaseExpiresAt, Project project) {
        Instant now = Instant.now();
        AgentTask t = new AgentTask();
        t.setTaskId(id);
        t.setUser(testUser);
        t.setProject(project);
        t.setGoal("Test task " + id);
        t.setStatus("running");
        t.setWorkerId("old-worker-" + id);
        t.setLeaseExpiresAt(leaseExpiresAt);
        t.setCreatedAt(now.minusSeconds(3600));
        t.setUpdatedAt(now.minusSeconds(3600));
        t.setCurrentStep(1);
        return taskRepository.save(t);
    }

    @Test
    void eligibleExpiredTaskReconcilesOncePreservesHistoryIsIdempotentAndCannotBeReclaimed() {
        Instant now = Instant.now();
        AgentTask eligible = saveRunningTask("r8-elig-1", now.minusSeconds(600), null);

        // Historical completed action must remain unchanged
        AgentTaskAction hist = new AgentTaskAction();
        hist.setTask(eligible);
        hist.setStep(1);
        hist.setTool("browser");
        hist.setAction("navigate");
        hist.setAttempt(1);
        hist.setResultStatus("ok");
        hist.setSuccessful(true);
        hist.setCompleted(true);
        hist.setExecutionState("succeeded");
        hist.setIdempotencyKey("hist-1");
        hist.setCreatedAt(now.minusSeconds(3500));
        actionRepository.save(hist);

        // 1. First reconciliation transitions once
        var sum1 = reconciliationService.reconcileAllEligible("batch-1", now);
        assertEquals(1, sum1.eligibleFound());
        assertEquals(1, sum1.reconciledCount());
        AgentTask after = taskRepository.findById("r8-elig-1").orElseThrow();
        assertEquals("cancelled", after.getStatus());
        assertNull(after.getWorkerId());
        assertNull(after.getLeaseExpiresAt());
        assertNotNull(after.getFinishedAt());

        // Historical action untouched + audit action appended
        var actions = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc("r8-elig-1", testUser.getId());
        assertEquals(2, actions.size());
        assertEquals("hist-1", actions.get(0).getIdempotencyKey());
        assertEquals("succeeded", actions.get(0).getExecutionState());

        // 2. Repeated invocation is idempotent (no duplicate transition or action)
        String idemOutcome = reconciliationService.reconcileExpiredTask("r8-elig-1", "batch-1", now);
        assertEquals("RECONCILED_IDEMPOTENT", idemOutcome);
        assertEquals(2, actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc("r8-elig-1", testUser.getId()).size());

        // 3. Worker claim cannot requeue or reclaim reconciled task
        Map<String, Object> claim = agentTaskService.claimNextTask(testUser, "new-worker", 60);
        assertNull(claim.get("task"));
    }

    @Test
    void blocksUnexpiredRenewedUnresolvedActionPendingApprovalActiveFileLeaseConcurrentChangeAndInvalidProject() {
        Instant now = Instant.now();

        // 1. Unexpired lease rejected
        saveRunningTask("r8-unexp", now.plusSeconds(120), null);
        // 2. Unresolved action blocks
        AgentTask tAct = saveRunningTask("r8-act", now.minusSeconds(600), null);
        AgentTaskAction unres = new AgentTaskAction();
        unres.setTask(tAct);
        unres.setStep(1);
        unres.setTool("terminal");
        unres.setAction("exec");
        unres.setAttempt(1);
        unres.setResultStatus("started");
        unres.setSuccessful(false);
        unres.setCompleted(false);
        unres.setExecutionState("started");
        unres.setIdempotencyKey("unres-1");
        unres.setCreatedAt(now.minusSeconds(500));
        actionRepository.save(unres);

        // 3. Pending approval blocks
        AgentTask tAp = saveRunningTask("r8-ap", now.minusSeconds(600), null);
        ApprovalRequest ap = new ApprovalRequest();
        ap.setApprovalId("ap-r8-1");
        ap.setTask(tAp);
        ap.setUser(testUser);
        ap.setActionType("WRITE");
        ap.setResourceOrDestination("file.py");
        ap.setActionPreview("Edit");
        ap.setPayloadHash("a".repeat(64));
        ap.setIdempotencyKey("ap-idem-r8");
        ap.setNonceHash("b".repeat(64));
        ap.setPolicyName("test");
        ap.setRiskLevel(ApprovalRiskLevel.HIGH);
        ap.setStatus(ApprovalState.PENDING);
        ap.setAuditHistoryJson("[]");
        ap.setExpiresAt(now.plusSeconds(600));
        ap.setCreatedAt(now);
        ap.setUpdatedAt(now);
        approvalRequestRepository.save(ap);

        // 4. Active file lease blocks
        AgentTask tFl = saveRunningTask("r8-fl", now.minusSeconds(600), testProject);
        ProjectFileLease fl = new ProjectFileLease();
        fl.setProject(testProject);
        fl.setCanonicalRelativePath("src/a.py");
        fl.setTaskId("r8-fl");
        fl.setWorkerId("old-worker-r8-fl");
        fl.setFencingToken(1L);
        fl.setState(ProjectFileLease.STATE_HELD);
        fl.setAcquiredAt(now.minusSeconds(10));
        fl.setLeaseExpiresAt(now.plusSeconds(120));
        fl.setCreatedAt(now);
        fl.setUpdatedAt(now);
        fileLeaseRepository.save(fl);

        // 5. Invalid project ownership blocks
        Project otherProj = new Project();
        otherProj.setName("Other R8");
        otherProj.setProjectPath("/tmp/r8_other");
        otherProj.setUserEmail(otherUser.getEmail());
        otherProj = projectRepository.save(otherProj);
        saveRunningTask("r8-badproj", now.minusSeconds(600), otherProj);

        // None of these 5 should be eligible
        assertTrue(reconciliationService.findEligibleCandidateTaskIds(now).isEmpty());

        // 6. Renewed lease or concurrent status change before locked reconcile is safely rejected
        AgentTask tRenew = saveRunningTask("r8-renew", now.minusSeconds(600), null);
        tRenew.setLeaseExpiresAt(now.plusSeconds(300));
        taskRepository.save(tRenew);
        assertEquals("SKIPPED_LEASE_UNEXPIRED_OR_MISSING", reconciliationService.reconcileExpiredTask("r8-renew", "b2", now));
        assertEquals("running", taskRepository.findById("r8-renew").orElseThrow().getStatus());

        AgentTask tDone = saveRunningTask("r8-done", now.minusSeconds(600), null);
        tDone.setStatus("completed");
        taskRepository.save(tDone);
        assertEquals("SKIPPED_STATUS_NOT_RUNNING", reconciliationService.reconcileExpiredTask("r8-done", "b2", now));
        assertEquals("completed", taskRepository.findById("r8-done").orElseThrow().getStatus());
    }
}
