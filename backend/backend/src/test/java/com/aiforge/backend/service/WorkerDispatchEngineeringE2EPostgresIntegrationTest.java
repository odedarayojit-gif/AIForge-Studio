package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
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
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 49F: Real Worker-slot task-claim and dispatch integration verification
 * against isolated Spring Boot + disposable Testcontainers PostgreSQL.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WorkerDispatchEngineeringE2EPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("step49f_worker", true);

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
    private String sessionId;

    @BeforeEach
    void setUp() throws Exception {
        String jdbcUrl = ISOLATED_DB.getJdbcUrl();
        assertFalse(jdbcUrl.contains("aiforge_vector"));
        assertFalse(jdbcUrl.contains(":5433"));

        DatabaseMigrationRunner.runMigrations(dataSource);

        // Ensure no leftover non-terminal tasks from previous test methods
        taskRepository.findAll().forEach(t -> {
            if (!"completed".equalsIgnoreCase(t.getStatus()) && !"failed".equalsIgnoreCase(t.getStatus()) && !"cancelled".equalsIgnoreCase(t.getStatus())) {
                t.setStatus("cancelled");
                taskRepository.save(t);
            }
        });

        testUser = userRepository.findByEmail("step49f_worker@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Step49F Worker Tester");
            u.setEmail("step49f_worker@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        jwt = jwtService.generateToken(testUser.getEmail());

        testProject = new Project();
        testProject.setName("Step49F Worker Project " + System.nanoTime());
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

    private void writeWorkspaceFile(String relPath, String content) throws Exception {
        Path target = tempProjectRoot.resolve(relPath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    private String hashWorkspaceFile(String relPath) throws Exception {
        return PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                Files.readAllBytes(tempProjectRoot.resolve(relPath))
        );
    }

    private AgentTask queueEngineeringTask(String prefix, int maxFixIterations, boolean requiresApproval) throws Exception {
        String taskId = prefix + "-" + (System.nanoTime() % 1_000_000_000L);
        AgentTask t = new AgentTask();
        t.setTaskId(taskId);
        t.setUser(testUser);
        t.setProject(testProject);
        t.setGoal("Worker dispatch engineering task " + taskId);
        t.setTaskType("guarded_engineering");
        t.setStatus("queued");
        t.setCurrentStep(0);
        Instant now = Instant.now();
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        String ckptJson = objectMapper.writeValueAsString(Map.of(
                "engineering_spec", Map.of(
                        "test_command", "python -m unittest discover -s tests",
                        "target_files", java.util.List.of("src/calc.py", "src/helper.py"),
                        "max_fix_iterations", maxFixIterations,
                        "requires_approval", requiresApproval
                )
        ));
        t.setCheckpointJson(ckptJson);
        AgentTask saved = taskRepository.save(t);
        engineeringPolicyService.createAndAuthorizePolicy(
                testUser,
                saved,
                testProject,
                new com.aiforge.backend.dto.EngineeringPolicyRequest(
                        java.util.List.of("src/calc.py", "src/helper.py"),
                        java.util.List.of("tests/test_calc.py"),
                        java.util.List.of("src/calc.py", "src/helper.py"),
                        "PYTHON_UNITTEST",
                        "python -m unittest discover -s tests",
                        maxFixIterations,
                        requiresApproval,
                        false,
                        false
                )
        );
        if (!requiresApproval) {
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
        }
        sessionId = workspaceSessionService.createOrGetActiveSession(testUser.getId(), null).getSessionId();
        workspaceSessionService.authorizeTask(testUser.getId(), sessionId, saved.getTaskId());
        return saved;
    }

    private JsonNode runWorkerHarness(String scenario) throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath().normalize().getParent().getParent();
        Path script = repoRoot.resolve("voice-bridge").resolve("step49f_worker_dispatch_harness.py");
        assertTrue(Files.exists(script), "Harness must exist at " + script);
        Path venvPy = repoRoot.resolve("voice-bridge").resolve(".venv").resolve("Scripts").resolve("python.exe");
        String pythonExe = Files.exists(venvPy) ? venvPy.toString() : "python";

        ProcessBuilder pb = new ProcessBuilder(
                pythonExe,
                script.toString(),
                "--scenario", scenario,
                "--base-url", "http://127.0.0.1:" + port
        );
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
            fail("Worker harness timed out for scenario " + scenario);
        }
        outThread.join(2000);
        errThread.join(2000);

        String stdout = outBuf.toString(StandardCharsets.UTF_8).trim();
        String stderr = errBuf.toString(StandardCharsets.UTF_8).trim();
        assertEquals(0, proc.exitValue(), "Worker harness failed for " + scenario + ": stderr=" + stderr + " stdout=" + stdout);
        String[] lines = stdout.split("\\R");
        return objectMapper.readTree(lines[lines.length - 1]);
    }

    @Test
    void queuedTaskClaimedByWorkerSlotCompletesFullGuardedEngineeringLifecycle() throws Exception {
        AgentTask queued = queueEngineeringTask("49f-ok", 1, false);
        JsonNode res = runWorkerHarness("success_worker_dispatch");

        assertEquals(queued.getTaskId(), res.path("claimed_task_id").asText());
        assertEquals("completed", res.path("final_task_status").asText());

        AgentTask persisted = taskRepository.findById(queued.getTaskId()).orElseThrow();
        assertEquals("completed", persisted.getStatus());
        assertNull(persisted.getWorkerId(), "Worker lease is released on terminal completion");
        assertNotNull(persisted.getExecutionPlanJson());
        assertNotNull(persisted.getCheckpointJson());
        assertTrue(persisted.getCheckpointJson().contains(res.path("worker_id").asText()), "Checkpoint must record owning worker_id");

        String expectedCalcHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                "def add(a, b):\n    return a + b\n".getBytes(StandardCharsets.UTF_8)
        );
        String expectedHelperHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                "def label():\n    return 'worker-fixed'\n".getBytes(StandardCharsets.UTF_8)
        );
        assertEquals(expectedCalcHash, hashWorkspaceFile("src/calc.py"));
        assertEquals(expectedHelperHash, hashWorkspaceFile("src/helper.py"));
    }

    @Test
    void duplicateDispatchPreventionEnsuresSingleWorkerClaim() throws Exception {
        AgentTask queued = queueEngineeringTask("49f-dup", 1, false);
        JsonNode res = runWorkerHarness("success_worker_dispatch");
        assertEquals(queued.getTaskId(), res.path("claimed_task_id").asText());

        // Second claim attempt by another worker sees no remaining queued task
        Map<String, Object> secondClaim = agentTaskService.claimNextTask(testUser, "worker-competing-slot", 60, sessionId);
        assertNull(secondClaim.get("task"));
    }

    @Test
    void workerDispatchFailurePathsEnforceApprovalStaleHashRollbackAndCancellation() throws Exception {
        String origCalc = hashWorkspaceFile("src/calc.py");
        String origHelper = hashWorkspaceFile("src/helper.py");

        // 1. Pending approval
        AgentTask apTask = queueEngineeringTask("49f-ap", 0, true);
        JsonNode apRes = runWorkerHarness("pending_approval_worker_dispatch");
        assertEquals(apTask.getTaskId(), apRes.path("claimed_task_id").asText(), apRes.toString());
        assertEquals("waiting_user", taskRepository.findById(apTask.getTaskId()).orElseThrow().getStatus(), apRes.toString());
        assertEquals(origCalc, hashWorkspaceFile("src/calc.py"));

        // 2. Stale hash
        AgentTask shTask = queueEngineeringTask("49f-sh", 0, false);
        runWorkerHarness("stale_hash_worker_dispatch");
        assertEquals("failed", taskRepository.findById(shTask.getTaskId()).orElseThrow().getStatus());
        assertEquals(origCalc, hashWorkspaceFile("src/calc.py"));

        // 3. Build failure + guarded rollback
        AgentTask rbTask = queueEngineeringTask("49f-rb", 0, false);
        runWorkerHarness("validation_failure_rollback_worker_dispatch");
        assertEquals("failed", taskRepository.findById(rbTask.getTaskId()).orElseThrow().getStatus());
        assertEquals(origCalc, hashWorkspaceFile("src/calc.py"));
        assertEquals(origHelper, hashWorkspaceFile("src/helper.py"));

        // 4. Cancelled before dispatch
        AgentTask cTask = queueEngineeringTask("49f-can", 0, false);
        runWorkerHarness("cancelled_before_dispatch");
        assertEquals(origCalc, hashWorkspaceFile("src/calc.py"));
        assertNotEquals("completed", taskRepository.findById(cTask.getTaskId()).orElseThrow().getStatus());
    }
}
