package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.controller.CodeAgentController;
import com.aiforge.backend.dto.FileLeaseAcquireRequest;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.ApprovalRequest;
import com.aiforge.backend.entity.ApprovalState;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ApprovalRiskLevel;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ApprovalRequestRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 49B: Real PostgreSQL integration tests for atomic BatchFixApplyService,
 * safe file-type/JSON-manifest policies, and CodeAgentController /apply-guarded-batch.
 */
@SpringBootTest
class GuardedBatchEngineeringPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("guarded_batch_eng", true);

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

    @Autowired private BatchFixApplyService batchFixApplyService;
    @Autowired private GuardedProjectFileWriterService guardedFileWriterService;
    @Autowired private ProjectFileLeaseService projectFileLeaseService;
    @Autowired private CodeAgentController codeAgentController;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private AgentTaskRepository taskRepository;
    @Autowired private EngineeringPolicyService engineeringPolicyService;
    @Autowired private ApprovalRequestRepository approvalRequestRepository;
    @Autowired private ApprovalGateService approvalGateService;
    @Autowired private ProjectFileLeaseRepository leaseRepository;
    @Autowired private DataSource dataSource;

    @TempDir
    Path tempProjectRoot;

    private User testUser;
    private Project testProject;

    @BeforeEach
    void setUp() throws Exception {
        String jdbcUrl = ISOLATED_DB.getJdbcUrl();
        assertFalse(jdbcUrl.contains("aiforge_vector"));
        assertFalse(jdbcUrl.contains(":5433"));

        DatabaseMigrationRunner.runMigrations(dataSource);
        approvalRequestRepository.deleteAll();

        testUser = userRepository.findByEmail("guarded_batch_tester@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Guarded Batch Tester");
            u.setEmail("guarded_batch_tester@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        String uniqueSuffix = String.valueOf(System.nanoTime());
        testProject = new Project();
        testProject.setName("Guarded Batch Test Project " + uniqueSuffix);
        testProject.setProjectPath(tempProjectRoot.toAbsolutePath().normalize().toString());
        testProject.setUserEmail(testUser.getEmail());
        testProject = projectRepository.save(testProject);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(testUser.getEmail(), "n/a", List.of())
        );
    }

    private String writeSampleFile(String relPath, String content) throws Exception {
        Path target = tempProjectRoot.resolve(relPath);
        Files.createDirectories(target.getParent());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(target, bytes);
        return PhysicalFileWriteTransactionExecutor.computeSha256Hex(bytes);
    }

    @Test
    void atomicBatchAppliesThreeFilesAndSupportsPyMjsCjsKtsGradleAndPackageJson() throws Exception {
        String hPy = writeSampleFile("src/worker.py", "def run():\n    return 1\n");
        String hMjs = writeSampleFile("scripts/check.mjs", "export const ok = false;\n");
        String hPkg = writeSampleFile("package.json", "{\"name\":\"demo\",\"version\":\"1.0.0\"}\n");
        writeSampleFile("legacy.cjs", "module.exports = 1;\n");
        writeSampleFile("build.gradle.kts", "plugins { java }\n");
        writeSampleFile("sub/build.gradle", "apply plugin: 'java'\n");

        assertTrue(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("src/worker.py")));
        assertTrue(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("scripts/check.mjs")));
        assertTrue(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("legacy.cjs")));
        assertTrue(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("build.gradle.kts")));
        assertTrue(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("sub/build.gradle")));
        assertTrue(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("package.json")));

        assertFalse(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("package-lock.json")));
        assertFalse(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("secrets.json")));
        assertFalse(PhysicalFileWriteTransactionExecutor.hasEditableExtension(tempProjectRoot.resolve("appsettings.json")));

        BatchFixExecutorService.BatchFixProposal proposal = new BatchFixExecutorService.BatchFixProposal(
                "Update 3 files atomically",
                List.of(
                        new BatchFixExecutorService.FileEditProposal("src/worker.py", "def run():\n    return 2\n", hPy),
                        new BatchFixExecutorService.FileEditProposal("scripts/check.mjs", "export const ok = true;\n", hMjs),
                        new BatchFixExecutorService.FileEditProposal("package.json", "{\"name\":\"demo\",\"version\":\"1.0.1\"}\n", hPkg)
                )
        );

        BatchFixApplyService.BatchApplyResult result = batchFixApplyService.applyProposal(
                testUser,
                testProject.getId(),
                testProject.getProjectPath(),
                proposal,
                false
        );

        assertTrue(result.isSuccess());
        assertEquals(3, result.getFiles().size());
        assertEquals("def run():\n    return 2\n", Files.readString(tempProjectRoot.resolve("src/worker.py")));
        assertEquals("export const ok = true;\n", Files.readString(tempProjectRoot.resolve("scripts/check.mjs")));
        assertEquals("{\"name\":\"demo\",\"version\":\"1.0.1\"}\n", Files.readString(tempProjectRoot.resolve("package.json")));
    }

    @Test
    void staleHashOnOneFileAbortsEntireBatchWithoutPartialMutation() throws Exception {
        String h1 = writeSampleFile("src/a.py", "a = 1\n");
        writeSampleFile("src/b.py", "b = 1\n");
        String staleHash = "0".repeat(64);

        BatchFixExecutorService.BatchFixProposal proposal = new BatchFixExecutorService.BatchFixProposal(
                "Stale hash test",
                List.of(
                        new BatchFixExecutorService.FileEditProposal("src/a.py", "a = 2\n", h1),
                        new BatchFixExecutorService.FileEditProposal("src/b.py", "b = 2\n", staleHash)
                )
        );

        BatchFixApplyService.BatchApplyResult result = batchFixApplyService.applyProposal(
                testUser,
                testProject.getId(),
                testProject.getProjectPath(),
                proposal,
                false
        );

        assertFalse(result.isSuccess());
        assertEquals("a = 1\n", Files.readString(tempProjectRoot.resolve("src/a.py")));
        assertEquals("b = 1\n", Files.readString(tempProjectRoot.resolve("src/b.py")));
    }

    @Test
    void restrictedJsonAndTraversalAreRejected() throws Exception {
        String hLock = writeSampleFile("package-lock.json", "{}\n");

        CodeAgentController.GuardedBatchEditItem lockItem = new CodeAgentController.GuardedBatchEditItem();
        lockItem.setRelativeFilePath("package-lock.json");
        lockItem.setNewContent("{\"tampered\":true}");
        lockItem.setExpectedCurrentHash(hLock);

        CodeAgentController.GuardedBatchEditRequest lockReq = new CodeAgentController.GuardedBatchEditRequest();
        lockReq.setProjectId(testProject.getId());
        lockReq.setEdits(List.of(lockItem));
        assertThrows(Exception.class, () -> codeAgentController.applyGuardedBatch(lockReq));

        CodeAgentController.GuardedBatchEditItem travItem = new CodeAgentController.GuardedBatchEditItem();
        travItem.setRelativeFilePath("../outside.py");
        travItem.setNewContent("x = 1");
        travItem.setExpectedCurrentHash("a".repeat(64));

        CodeAgentController.GuardedBatchEditRequest travReq = new CodeAgentController.GuardedBatchEditRequest();
        travReq.setProjectId(testProject.getId());
        travReq.setEdits(List.of(travItem));
        assertThrows(Exception.class, () -> codeAgentController.applyGuardedBatch(travReq));
    }

    @Test
    void autonomousBatchEnforcesWorkerLeaseApprovalGateAndIdempotencyReplay() throws Exception {
        String h1 = writeSampleFile("src/eng_a.py", "v = 1\n");
        String h2 = writeSampleFile("src/eng_b.mjs", "export const v = 1;\n");

        Instant now = Instant.now();
        AgentTask task = new AgentTask();
        task.setTaskId("task-49b-1");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setGoal("Apply guarded batch");
        task.setTaskType("guarded_engineering");
        task.setStatus("running");
        task.setWorkerId("worker-49b-1");
        task.setHeartbeatAt(now);
        task.setLeaseExpiresAt(now.plusSeconds(120));
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskRepository.save(task);
        engineeringPolicyService.createAndAuthorizePolicy(
                testUser,
                task,
                testProject,
                new com.aiforge.backend.dto.EngineeringPolicyRequest(
                        List.of("src/eng_a.py", "src/eng_b.mjs"),
                        List.of(),
                        List.of("src/eng_a.py", "src/eng_b.mjs"),
                        "PYTHON_UNITTEST",
                        "python -m unittest",
                        1,
                        false,
                        false,
                        false
                )
        );

        // 1. Stale worker rejected
        CodeAgentController.GuardedBatchEditItem i1 = new CodeAgentController.GuardedBatchEditItem();
        i1.setRelativeFilePath("src/eng_a.py");
        i1.setNewContent("v = 2\n");
        i1.setExpectedCurrentHash(h1);
        CodeAgentController.GuardedBatchEditItem i2 = new CodeAgentController.GuardedBatchEditItem();
        i2.setRelativeFilePath("src/eng_b.mjs");
        i2.setNewContent("export const v = 2;\n");
        i2.setExpectedCurrentHash(h2);

        CodeAgentController.GuardedBatchEditRequest staleReq = new CodeAgentController.GuardedBatchEditRequest();
        staleReq.setProjectId(testProject.getId());
        staleReq.setTaskId("task-49b-1");
        staleReq.setWorkerId("stale-worker");
        staleReq.setIdempotencyKey("k-stale");
        staleReq.setEdits(List.of(i1, i2));
        ResponseStatusException staleEx = assertThrows(ResponseStatusException.class, () -> codeAgentController.applyGuardedBatch(staleReq));
        assertTrue(staleEx.getReason().contains("lease_not_owned"));

        // 2. Pending approval blocks batch
        ApprovalRequest approval = new ApprovalRequest();
        approval.setApprovalId("ap-49b-1");
        approval.setTask(task);
        approval.setUser(testUser);
        approval.setActionType("BATCH_EDIT");
        approval.setResourceOrDestination("src/eng_a.py");
        approval.setActionPreview("Edit 2 files");
        approval.setPayloadHash("b".repeat(64));
        approval.setIdempotencyKey("ap-idem-49b-1");
        approval.setNonceHash("c".repeat(64));
        approval.setAuditHistoryJson("[]");
        approval.setPolicyName("autonomous_batch_edit");
        approval.setRiskLevel(ApprovalRiskLevel.HIGH);
        approval.setStatus(ApprovalState.PENDING);
        approval.setExpiresAt(now.plusSeconds(300));
        approval.setCreatedAt(now);
        approval.setUpdatedAt(now);
        approvalRequestRepository.save(approval);

        CodeAgentController.GuardedBatchEditRequest gatedReq = new CodeAgentController.GuardedBatchEditRequest();
        gatedReq.setProjectId(testProject.getId());
        gatedReq.setTaskId("task-49b-1");
        gatedReq.setWorkerId("worker-49b-1");
        gatedReq.setIdempotencyKey("k-gated");
        gatedReq.setEdits(List.of(i1, i2));
        ResponseStatusException gateEx = assertThrows(ResponseStatusException.class, () -> codeAgentController.applyGuardedBatch(gatedReq));
        assertTrue(gateEx.getReason().contains("approval_required"));

        // Clear approval & execute valid atomic autonomous batch + idempotent replay
        approval.setStatus(ApprovalState.APPROVED);
        approvalRequestRepository.save(approval);

        CodeAgentController.GuardedBatchEditRequest validReq = new CodeAgentController.GuardedBatchEditRequest();
        validReq.setProjectId(testProject.getId());
        validReq.setTaskId("task-49b-1");
        validReq.setWorkerId("worker-49b-1");
        validReq.setIdempotencyKey("k-valid-1");
        validReq.setEdits(List.of(i1, i2));

        CodeAgentController.GuardedBatchEditResponse okResp = codeAgentController.applyGuardedBatch(validReq);
        assertTrue(okResp.ok());
        assertFalse(okResp.idempotentReplay());
        assertEquals(2, okResp.files().size());
        assertEquals("v = 2\n", Files.readString(tempProjectRoot.resolve("src/eng_a.py")));
        assertEquals("export const v = 2;\n", Files.readString(tempProjectRoot.resolve("src/eng_b.mjs")));

        // Duplicate idempotencyKey replays safely without failing on now-changed file hashes
        CodeAgentController.GuardedBatchEditResponse replayResp = codeAgentController.applyGuardedBatch(validReq);
        assertTrue(replayResp.ok());
        assertTrue(replayResp.idempotentReplay());

        // Conflicting interactive write while autonomous lease is active is rejected
        assertThrows(Exception.class, () -> guardedFileWriterService.executeWrite(
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        testUser,
                        testProject.getId(),
                        null,
                        null,
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("src/eng_a.py", "v = 99\n")
                )
        ));

        // Conflicting lease acquisition by another task/worker is rejected
        AgentTask otherTask = new AgentTask();
        otherTask.setTaskId("task-49b-2");
        otherTask.setUser(testUser);
        otherTask.setProject(testProject);
        otherTask.setGoal("Other task");
        otherTask.setStatus("running");
        otherTask.setWorkerId("worker-49b-2");
        otherTask.setHeartbeatAt(now);
        otherTask.setLeaseExpiresAt(now.plusSeconds(120));
        otherTask.setCreatedAt(now);
        otherTask.setUpdatedAt(now);
        taskRepository.save(otherTask);

        assertThrows(Exception.class, () -> projectFileLeaseService.acquireLeases(
                testUser,
                testProject.getId(),
                new FileLeaseAcquireRequest("task-49b-2", "worker-49b-2", List.of("src/eng_a.py"), 60)
        ));
    }

    @Test
    void postWriteValidationFailureTriggersAtomicRollbackAndProtectsNewerUserEdits() throws Exception {
        String hJs = writeSampleFile("frontend/src/bad.js", "export const x = 1;\n");
        String hPy = writeSampleFile("src/helper.py", "def helper():\n    return 1\n");

        BatchFixExecutorService.BatchFixProposal proposal = new BatchFixExecutorService.BatchFixProposal(
                "Frontend edit triggers post-write validation failure",
                List.of(
                        new BatchFixExecutorService.FileEditProposal("frontend/src/bad.js", "export const x = 2;\n", hJs),
                        new BatchFixExecutorService.FileEditProposal("src/helper.py", "def helper():\n    return 2\n", hPy)
                )
        );

        BatchFixApplyService.BatchApplyResult result = batchFixApplyService.applyProposal(
                testUser,
                testProject.getId(),
                testProject.getProjectPath(),
                proposal,
                true
        );

        assertFalse(result.isSuccess());
        assertEquals("export const x = 1;\n", Files.readString(tempProjectRoot.resolve("frontend/src/bad.js")));
        assertEquals("def helper():\n    return 1\n", Files.readString(tempProjectRoot.resolve("src/helper.py")));

        // Verify rollback refuses to overwrite newer user edits when appliedContentHash no longer matches disk
        PhysicalFileWriteTransactionExecutor.WriteResultItem applied = guardedFileWriterService.executeWrite(
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        testUser,
                        testProject.getId(),
                        null,
                        null,
                        new GuardedProjectFileWriterService.FileWriteItem(
                                "src/helper.py",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "def helper():\n    return 3\n".getBytes(StandardCharsets.UTF_8),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                null,
                                hPy
                        )
                )
        );
        // Simulate newer user edit after transaction
        writeSampleFile("src/helper.py", "def helper():\n    return 999\n");

        assertThrows(Exception.class, () -> guardedFileWriterService.executeWrite(
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        testUser,
                        testProject.getId(),
                        null,
                        null,
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveRestoreBackup(
                                "src/helper.py",
                                applied.backupId(),
                                applied.contentHash()
                        )
                )
        ));
        assertEquals("def helper():\n    return 999\n", Files.readString(tempProjectRoot.resolve("src/helper.py")));
    }

    @Test
    void unifiedProjectContextProvidesBoundedHashedContextRedactsSecretsAndEnforcesOwnership() throws Exception {
        writeSampleFile("pom.xml", "<project><artifactId>demo</artifactId></project>\n");
        String pyHash = writeSampleFile("src/app.py", "API_KEY=sk-secretvalue1234567890abcd\ndef run():\n    return 1\n");
        writeSampleFile(".env", "DB_PASSWORD=topsecret\n");
        writeSampleFile("node_modules/pkg/index.js", "module.exports = 1;\n");

        CodeAgentController.UnifiedProjectContextRequest req = new CodeAgentController.UnifiedProjectContextRequest();
        req.setProjectId(testProject.getId());
        req.setObjective("Fix src/app.py");
        req.setTargetFiles(List.of("src/app.py"));
        req.setMaxFiles(5);

        CodeAgentController.UnifiedProjectContextResponse resp = codeAgentController.unifiedProjectContext(req);
        assertTrue(resp.ok());
        assertEquals(testUser.getId(), resp.ownerUserId());
        assertTrue(resp.buildSystems().contains("maven"));
        assertTrue(resp.languages().contains("python"));
        assertTrue(resp.prioritizedFiles().stream().anyMatch(f -> f.relativePath().equals("src/app.py") && pyHash.equals(f.sha256())));
        assertFalse(resp.prioritizedFiles().stream().anyMatch(f -> f.relativePath().contains(".env") || f.relativePath().contains("node_modules")));
        String appPreview = resp.prioritizedFiles().stream()
                .filter(f -> f.relativePath().equals("src/app.py"))
                .findFirst().orElseThrow().redactedPreview();
        assertFalse(appPreview.contains("sk-secretvalue1234567890abcd"));

        // Different user cannot inspect this project's unified context
        User otherUser = userRepository.findByEmail("other_ctx_user@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Other User");
            u.setEmail("other_ctx_user@aiforge.com");
            u.setPassword("hashed");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(otherUser.getEmail(), "n/a", List.of())
        );
        assertThrows(ResponseStatusException.class, () -> codeAgentController.unifiedProjectContext(req));
    }

    @Test
    void guardedBatchRejectsMissingApprovalWhenPolicyRequiresApprovalAndPermitsAfterApproval() throws Exception {
        String h1 = writeSampleFile("src/approved_target.py", "def f():\n    return 0\n");

        Instant now = Instant.now();
        AgentTask task = new AgentTask();
        task.setTaskId("task-r13-2-approval");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setGoal("Update approved_target.py");
        task.setTaskType("engineering");
        task.setStatus("running");
        task.setWorkerId("worker-r13-2");
        task.setHeartbeatAt(now);
        task.setLeaseExpiresAt(now.plusSeconds(120));
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskRepository.save(task);
        engineeringPolicyService.createAndAuthorizePolicy(
                testUser,
                task,
                testProject,
                new com.aiforge.backend.dto.EngineeringPolicyRequest(
                        List.of("src/approved_target.py"),
                        List.of(),
                        List.of("src/approved_target.py"),
                        "PYTHON_UNITTEST",
                        "python -m unittest",
                        1,
                        true,
                        false,
                        false
                )
        );

        CodeAgentController.GuardedBatchEditItem item = new CodeAgentController.GuardedBatchEditItem();
        item.setRelativeFilePath("src/approved_target.py");
        item.setNewContent("def f():\n    return 1\n");
        item.setExpectedCurrentHash(h1);

        CodeAgentController.GuardedBatchEditRequest req = new CodeAgentController.GuardedBatchEditRequest();
        req.setProjectId(testProject.getId());
        req.setTaskId(task.getTaskId());
        req.setWorkerId("worker-r13-2");
        req.setIdempotencyKey("idem-r13-2-no-approval");
        req.setEdits(List.of(item));

        // 1. Missing ApprovalRequest -> 409 CONFLICT
        ResponseStatusException noApproval = assertThrows(ResponseStatusException.class, () -> codeAgentController.applyGuardedBatch(req));
        assertEquals(409, noApproval.getStatusCode().value());

        // 2. Prepare + Approve -> guarded batch succeeds
        Map<String, Object> prep = approvalGateService.prepareApproval(
                testUser,
                task.getTaskId(),
                "guarded_batch_edit",
                "src/approved_target.py",
                "diff preview",
                Map.of("task_id", task.getTaskId(), "edits", List.of("src/approved_target.py")),
                "eng-proposal:r13-2",
                "HIGH",
                3600L
        );
        assertEquals(true, prep.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> apObj = (Map<String, Object>) prep.get("approval");
        String approvalId = String.valueOf(apObj.get("approval_id"));
        String payloadHash = String.valueOf(apObj.get("payload_hash"));

        Map<String, Object> approved = approvalGateService.approve(testUser, task.getTaskId(), approvalId, payloadHash, "LGTM");
        assertEquals(true, approved.get("ok"));

        // Re-claim running state as worker
        task.setStatus("running");
        task.setWorkerId("worker-r13-2");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(120));
        taskRepository.save(task);

        req.setIdempotencyKey("idem-r13-2-approved");
        CodeAgentController.GuardedBatchEditResponse resp = codeAgentController.applyGuardedBatch(req);
        assertTrue(resp.ok());
    }
}
