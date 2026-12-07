package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.security.JwtService;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 49E: True End-to-End Integration Verification.
 * Real Python AutonomousEngineeringOrchestrator + BackendTaskStateStore
 * -> Authenticated Spring Boot REST API (random port, test profile)
 * -> Disposable Testcontainers PostgreSQL
 * -> Guarded file transaction on isolated @TempDir workspace
 * -> Real test validation -> Completion or Guarded Rollback.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AutonomousEngineeringE2EPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("e2e_eng", true);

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

    @LocalServerPort
    private int port;

    @Autowired private JwtService jwtService;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private AgentTaskRepository taskRepository;
    @Autowired private AgentTaskActionRepository actionRepository;
    @Autowired private AgentTaskService agentTaskService;
    @Autowired private EngineeringPolicyService engineeringPolicyService;
    @Autowired private WorkspaceSessionService workspaceSessionService;
    @Autowired private com.aiforge.backend.repository.ApprovalRequestRepository approvalRequestRepository;
    @Autowired private DataSource dataSource;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempProjectRoot;

    private User testUser;
    private Project testProject;
    private String jwt;

    @BeforeEach
    void setUp() throws Exception {
        String jdbcUrl = ISOLATED_DB.getJdbcUrl();
        assertFalse(jdbcUrl.contains("aiforge_vector"), "Must never touch production DB");
        assertFalse(jdbcUrl.contains(":5433"), "Must never touch production port");

        DatabaseMigrationRunner.runMigrations(dataSource);

        testUser = userRepository.findByEmail("step49e_e2e@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Step49E E2E Tester");
            u.setEmail("step49e_e2e@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        jwt = jwtService.generateToken(testUser.getEmail());

        testProject = new Project();
        testProject.setName("Step49E E2E Project " + System.nanoTime());
        testProject.setProjectPath(tempProjectRoot.toAbsolutePath().normalize().toString());
        testProject.setUserEmail(testUser.getEmail());
        testProject = projectRepository.save(testProject);

        writeWorkspaceFile("src/calc.py", "def add(a, b):\n    return a - b\n");
        writeWorkspaceFile("src/helper.py", "def label():\n    return 'orig'\n");
        writeWorkspaceFile(
                "tests/test_calc.py",
                "import unittest\nfrom src.calc import add\n\nclass TestCalc(unittest.TestCase):\n    def test_add(self):\n        self.assertEqual(add(2, 3), 5)\n\nif __name__ == '__main__':\n    unittest.main()\n"
        );
    }

    private String writeWorkspaceFile(String relPath, String content) throws Exception {
        Path target = tempProjectRoot.resolve(relPath);
        Files.createDirectories(target.getParent());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(target, bytes);
        return PhysicalFileWriteTransactionExecutor.computeSha256Hex(bytes);
    }

    private String readWorkspaceFile(String relPath) throws Exception {
        return Files.readString(tempProjectRoot.resolve(relPath), StandardCharsets.UTF_8);
    }

    private String hashWorkspaceFile(String relPath) throws Exception {
        return PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                Files.readAllBytes(tempProjectRoot.resolve(relPath))
        );
    }

    private String shortId(String prefix) {
        return prefix + "-" + (System.nanoTime() % 1_000_000_000L);
    }

    private AgentTask createOwnedRunningTask(String taskId, String workerId) {
        AgentTask t = new AgentTask();
        t.setTaskId(taskId);
        t.setUser(testUser);
        t.setProject(testProject);
        t.setGoal("Step 49E E2E task " + taskId);
        t.setTaskType("guarded_engineering");
        t.setStatus("running");
        t.setWorkerId(workerId);
        Instant now = Instant.now();
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        t.setLeaseExpiresAt(now.plusSeconds(120));
        t.setCurrentStep(1);
        AgentTask saved = taskRepository.save(t);
        engineeringPolicyService.createAndAuthorizePolicy(
                testUser,
                saved,
                testProject,
                new com.aiforge.backend.dto.EngineeringPolicyRequest(
                        List.of("src/calc.py", "src/helper.py"),
                        List.of("tests/test_calc.py"),
                        List.of("src/calc.py", "src/helper.py"),
                        "PYTHON_UNITTEST",
                        "python -m unittest discover -s tests",
                        2,
                        false,
                        false,
                        false
                )
        );
        com.aiforge.backend.entity.ApprovalRequest approvedReq = new com.aiforge.backend.entity.ApprovalRequest();
        approvedReq.setApprovalId("ap-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        approvedReq.setTask(saved);
        approvedReq.setUser(testUser);
        approvedReq.setActionType("apply_guarded_batch");
        approvedReq.setResourceOrDestination("src/calc.py");
        approvedReq.setActionPreview("Test pre-approved");
        approvedReq.setPayloadHash("0".repeat(64));
        approvedReq.setIdempotencyKey("idem-pre-" + taskId);
        approvedReq.setRiskLevel(com.aiforge.backend.entity.ApprovalRiskLevel.HIGH);
        approvedReq.setPolicyName("BALANCED_AUTONOMY");
        approvedReq.setNonceHash("1".repeat(64));
        approvedReq.setAuditHistoryJson("[]");
        approvedReq.setExecutionState("NOT_EXECUTED");
        approvedReq.setStatus(com.aiforge.backend.entity.ApprovalState.APPROVED);
        approvedReq.setRequiredConfirmations(1);
        approvedReq.setConfirmationStep(1);
        approvedReq.setCreatedAt(now);
        approvedReq.setUpdatedAt(now);
        approvedReq.setDecidedAt(now);
        approvedReq.setExpiresAt(now.plusSeconds(900));
        approvedReq.setDecidedByUserId(testUser.getId());
        approvalRequestRepository.save(approvedReq);
        return saved;
    }

    private JsonNode runPythonHarness(String scenario, String taskId, String workerId) throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath().normalize().getParent().getParent();
        Path script = repoRoot.resolve("voice-bridge").resolve("step49e_e2e_harness.py");
        assertTrue(Files.exists(script), "Harness script must exist at " + script);

        ProcessBuilder pb = new ProcessBuilder(
                "python",
                script.toString(),
                "--scenario", scenario,
                "--base-url", "http://127.0.0.1:" + port,
                "--project-id", String.valueOf(testProject.getId()),
                "--task-id", taskId,
                "--worker-id", workerId,
                "--workspace", tempProjectRoot.toAbsolutePath().normalize().toString()
        );
        String sessionId = workspaceSessionService.createOrGetActiveSession(testUser.getId(), null).getSessionId();
        workspaceSessionService.authorizeTask(testUser.getId(), sessionId, taskId);
        pb.environment().put("AIFORGE_JWT", jwt);
        pb.environment().put("AIFORGE_WORKSPACE_SESSION_ID", sessionId);
        pb.redirectErrorStream(false);

        Process proc = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread outThread = new Thread(() -> {
            try { proc.getInputStream().transferTo(outBuf); } catch (Exception ignored) {}
        });
        Thread errThread = new Thread(() -> {
            try { proc.getErrorStream().transferTo(errBuf); } catch (Exception ignored) {}
        });
        outThread.start();
        errThread.start();

        boolean finished = proc.waitFor(45, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            fail("Python harness timed out for scenario " + scenario);
        }
        outThread.join(2000);
        errThread.join(2000);

        String stdout = outBuf.toString(StandardCharsets.UTF_8).trim();
        String stderr = errBuf.toString(StandardCharsets.UTF_8).trim();
        assertEquals(0, proc.exitValue(), "Python harness failed for " + scenario + ": stderr=" + stderr + " stdout=" + stdout);
        String[] lines = stdout.split("\\R");
        return objectMapper.readTree(lines[lines.length - 1]);
    }

    @Test
    void successE2EWorkflowCompletesWithMultiFileTransactionCheckpointsAndActions() throws Exception {
        String taskId = shortId("e2e-ok");
        String workerId = "worker-ok";
        createOwnedRunningTask(taskId, workerId);

        JsonNode res = runPythonHarness("success_e2e", taskId, workerId);
        assertTrue(res.path("ok").asBoolean(), res.toString());
        assertEquals("completed", res.path("status").asText());

        AgentTask persisted = taskRepository.findById(taskId).orElseThrow();
        assertEquals("completed", persisted.getStatus());
        assertNotNull(persisted.getExecutionPlanJson());
        assertNotNull(persisted.getCheckpointJson());
        assertTrue(readWorkspaceFile("src/calc.py").contains("return a + b"));
        assertTrue(readWorkspaceFile("src/helper.py").contains("return 'fixed'"));
    }

    @Test
    void staleFileHashRejectsEntireBatchAndLeavesWorkspaceUnchanged() throws Exception {
        String taskId = shortId("e2e-hash");
        String workerId = "worker-stale-hash";
        createOwnedRunningTask(taskId, workerId);
        String beforeHash = hashWorkspaceFile("src/calc.py");

        JsonNode res = runPythonHarness("stale_hash_reject", taskId, workerId);
        assertFalse(res.path("ok").asBoolean());
        assertEquals(beforeHash, hashWorkspaceFile("src/calc.py"));
        AgentTask persisted = taskRepository.findById(taskId).orElseThrow();
        assertEquals("failed", persisted.getStatus());
    }

    @Test
    void staleWorkerOwnershipPreventsModifications() throws Exception {
        String taskId = shortId("e2e-wk");
        createOwnedRunningTask(taskId, "worker-real-owner");
        String beforeHash = hashWorkspaceFile("src/calc.py");

        JsonNode res = runPythonHarness("stale_worker_lease", taskId, "worker-attacker");
        assertFalse(res.path("ok").asBoolean());
        assertEquals("stale_worker_lease_rejected", res.path("status").asText());
        assertEquals(beforeHash, hashWorkspaceFile("src/calc.py"));
    }

    @Test
    void pendingApprovalBlocksGuardedEditsAndEntersWaitingUser() throws Exception {
        String taskId = shortId("e2e-ap");
        String workerId = "worker-approval";
        createOwnedRunningTask(taskId, workerId);
        String beforeHash = hashWorkspaceFile("src/calc.py");

        JsonNode res = runPythonHarness("pending_approval_blocks", taskId, workerId);
        assertFalse(res.path("ok").asBoolean());
        assertEquals("waiting_user", res.path("status").asText());
        assertEquals(beforeHash, hashWorkspaceFile("src/calc.py"));
        AgentTask persisted = taskRepository.findById(taskId).orElseThrow();
        assertEquals("waiting_user", persisted.getStatus());
    }

    @Test
    void buildFailureTriggersGuardedRollbackRestoringExactHashes() throws Exception {
        String taskId = shortId("e2e-rb");
        String workerId = "worker-rollback";
        createOwnedRunningTask(taskId, workerId);
        String origCalcHash = hashWorkspaceFile("src/calc.py");
        String origHelperHash = hashWorkspaceFile("src/helper.py");

        JsonNode res = runPythonHarness("build_failure_rollback", taskId, workerId);
        assertFalse(res.path("ok").asBoolean());
        assertEquals("failed", res.path("status").asText());
        assertTrue(res.path("rollback").path("ok").asBoolean());
        assertEquals(origCalcHash, hashWorkspaceFile("src/calc.py"));
        assertEquals(origHelperHash, hashWorkspaceFile("src/helper.py"));
        AgentTask persisted = taskRepository.findById(taskId).orElseThrow();
        assertEquals("failed", persisted.getStatus());
    }

    @Test
    void newerUserEditIsNeverOverwrittenDuringRollbackAndLeavesUnresolvedState() throws Exception {
        String taskId = shortId("e2e-ue");
        String workerId = "worker-user-edit";
        createOwnedRunningTask(taskId, workerId);

        JsonNode res = runPythonHarness("newer_user_edit_rollback_conflict", taskId, workerId);
        assertFalse(res.path("ok").asBoolean());
        assertEquals("rollback_unresolved", res.path("status").asText());
        assertTrue(readWorkspaceFile("src/calc.py").contains("# user edit"));
        AgentTask persisted = taskRepository.findById(taskId).orElseThrow();
        assertNotEquals("completed", persisted.getStatus());
        List<AgentTaskAction> actions = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(taskId, testUser.getId());
        assertFalse(actions.isEmpty(), "Unresolved rollback action must be recorded");
    }

    @Test
    void environmentFailureStopsRetriesAndAuthFailureEntersWaitingUser() throws Exception {
        String envTaskId = shortId("e2e-env");
        createOwnedRunningTask(envTaskId, "worker-env");
        String origHash = hashWorkspaceFile("src/calc.py");

        JsonNode envRes = runPythonHarness("environment_failure_stops_retries", envTaskId, "worker-env");
        assertFalse(envRes.path("ok").asBoolean());
        assertEquals("environment_failure", envRes.path("reason").asText());
        assertEquals(1, envRes.path("proposal_calls").asInt(), "Environment failure must stop code retries");
        assertEquals(origHash, hashWorkspaceFile("src/calc.py"));

        String authTaskId = shortId("e2e-auth");
        createOwnedRunningTask(authTaskId, "worker-auth");
        JsonNode authRes = runPythonHarness("auth_failure_waiting_user", authTaskId, "worker-auth");
        assertFalse(authRes.path("ok").asBoolean());
        assertEquals("waiting_user", authRes.path("status").asText());
        assertEquals(origHash, hashWorkspaceFile("src/calc.py"));
        assertEquals("waiting_user", taskRepository.findById(authTaskId).orElseThrow().getStatus());
    }

    @Test
    void correctionLimitEnforcedAndWorkerInterruptionPreservesCheckpointsAndUnresolvedActionBlocksCompletion() throws Exception {
        String limitTaskId = shortId("e2e-lim");
        createOwnedRunningTask(limitTaskId, "worker-limit");
        String origHash = hashWorkspaceFile("src/calc.py");

        JsonNode limitRes = runPythonHarness("correction_limit_enforced", limitTaskId, "worker-limit");
        assertFalse(limitRes.path("ok").asBoolean());
        assertEquals(2, limitRes.path("proposal_calls").asInt(), "max_fix_iterations=1 allows initial + 1 correction");
        assertEquals(origHash, hashWorkspaceFile("src/calc.py"));

        String intTaskId = shortId("e2e-int");
        createOwnedRunningTask(intTaskId, "worker-int");
        JsonNode intRes = runPythonHarness("worker_interruption_and_unresolved_action", intTaskId, "worker-int");
        assertFalse(intRes.path("ok").asBoolean());
        assertEquals("task_cancelled", intRes.path("status").asText());
        AgentTask persistedInt = taskRepository.findById(intTaskId).orElseThrow();
        assertNotNull(persistedInt.getExecutionPlanJson());

        // Unresolved action blocks task completion
        Map<String, Object> rec = agentTaskService.recordWorkerAction(
                testUser,
                intTaskId,
                "worker-int",
                "guarded_rollback",
                "rollback_conflict",
                Map.of("ok", false, "relativeFilePath", "src/calc.py"),
                "idem-unresolved-" + System.nanoTime(),
                "started",
                "src/calc.py"
        );
        assertTrue(Boolean.TRUE.equals(rec.get("ok")));
        Map<String, Object> blockedFinish = agentTaskService.finishWorkerTask(
                testUser,
                intTaskId,
                "worker-int",
                "completed"
        );
        assertFalse(Boolean.TRUE.equals(blockedFinish.get("ok")));
        assertEquals("unresolved_action_pending", blockedFinish.get("status"));
    }
}
