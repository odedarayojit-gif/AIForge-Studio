package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.controller.CodeAgentController;
import com.aiforge.backend.dto.EngineeringPolicyRequest;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.EngineeringTaskPolicy;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.EngineeringTaskPolicyRepository;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.security.JwtService;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 49G-R3: Testcontainers PostgreSQL integration tests proving immutable,
 * server-authoritative engineering policy enforcement on every guarded batch edit.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class EngineeringPolicyPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("eng_policy", true);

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
    @Autowired private AgentTaskService agentTaskService;
    @Autowired private EngineeringPolicyService engineeringPolicyService;
    @Autowired private WorkspaceSessionService workspaceSessionService;
    @Autowired private com.aiforge.backend.repository.ApprovalRequestRepository approvalRequestRepository;
    @Autowired private EngineeringTaskPolicyRepository policyRepository;
    @Autowired private AgentTaskRepository taskRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private CodeAgentController codeAgentController;
    @Autowired private DataSource dataSource;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @TempDir
    Path tempProjectRoot;

    private User testUser;
    private Project testProject;
    private Project otherProject;
    private String jwt;

    @BeforeEach
    void setUp() throws Exception {
        String jdbcUrl = ISOLATED_DB.getJdbcUrl();
        assertFalse(jdbcUrl.contains("aiforge_vector"));
        assertFalse(jdbcUrl.contains(":5433"));

        DatabaseMigrationRunner.runMigrations(dataSource);

        testUser = userRepository.findByEmail("step49g_policy@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Step49G Policy Tester");
            u.setEmail("step49g_policy@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        jwt = jwtService.generateToken(testUser.getEmail());

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(testUser.getEmail(), "n/a", List.of())
        );

        testProject = new Project();
        testProject.setName("Policy Project " + System.nanoTime());
        testProject.setProjectPath(tempProjectRoot.toAbsolutePath().normalize().toString());
        testProject.setUserEmail(testUser.getEmail());
        testProject = projectRepository.save(testProject);

        Path otherDir = Files.createTempDirectory("aiforge_other_proj");
        otherProject = new Project();
        otherProject.setName("Other Policy Project " + System.nanoTime());
        otherProject.setProjectPath(otherDir.toAbsolutePath().normalize().toString());
        otherProject.setUserEmail(testUser.getEmail());
        otherProject = projectRepository.save(otherProject);

        writeFile("src/discount.py", "def apply_discount(p, d):\n    return p - d\n");
        writeFile("src/other.py", "x = 1\n");
        writeFile("tests/test_discount.py", "import unittest\n");
    }

    private String writeFile(String relPath, String content) throws Exception {
        Path p = tempProjectRoot.resolve(relPath);
        Files.createDirectories(p.getParent());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(p, bytes);
        return PhysicalFileWriteTransactionExecutor.computeSha256Hex(bytes);
    }

    private String hashFile(String relPath) throws Exception {
        return PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                Files.readAllBytes(tempProjectRoot.resolve(relPath))
        );
    }

    private HttpResponse<String> postGuardedBatchHttp(Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/code-agent/apply-guarded-batch"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + jwt)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void policyCreationImmutabilityAndTamperResistantServerEnforcementViaRealHttp() throws Exception {
        // 1. Missing policy fails closed at engineering task creation
        assertThrows(ResponseStatusException.class, () ->
                agentTaskService.startTask(
                        testUser, "Fix discount", testProject.getId(), null, false,
                        "engineering", null, null, null, null
                )
        );

        // 2. Overlapping allowedPaths and protectedPaths rejected
        assertThrows(ResponseStatusException.class, () ->
                agentTaskService.startTask(
                        testUser, "Fix discount", testProject.getId(), null, false,
                        "engineering", null, null, null,
                        new EngineeringPolicyRequest(
                                List.of("src/discount.py"), List.of("SRC/DISCOUNT.PY"),
                                List.of("src/discount.py"), "PYTHON_UNITTEST", null, 2, false, false, false
                        )
                )
        );

        // 3. Valid policy persisted transactionally
        Map<String, Object> created = agentTaskService.startTask(
                testUser, "Fix discount bug", testProject.getId(), null, false,
                "engineering", null, null, null,
                new EngineeringPolicyRequest(
                        List.of("src/discount.py"),
                        List.of("tests/test_discount.py"),
                        List.of("src/discount.py"),
                        "PYTHON_UNITTEST",
                        "python -m unittest discover -s tests -v",
                        2,
                        false,
                        false,
                        false
                )
        );
        String taskId = (String) ((Map<?, ?>) created.get("task")).get("task_id");
        EngineeringTaskPolicy origPolicy = policyRepository.findByTask_TaskId(taskId).orElseThrow();
        String origHash = origPolicy.getPolicyHash();

        // 4. Claim task and verify Worker checkpoint tampering CANNOT alter policy
        String sid = workspaceSessionService.createOrGetActiveSession(testUser.getId(), null).getSessionId();
        workspaceSessionService.authorizeTask(testUser.getId(), sid, taskId);
        Map<String, Object> claimed = agentTaskService.claimNextTask(testUser, "worker-r3", 120, sid);
        assertNotNull(claimed.get("task"));
        assertNotNull(((Map<?, ?>) claimed.get("task")).get("engineering_policy"));

        agentTaskService.saveWorkerCheckpoint(
                testUser,
                taskId,
                "worker-r3",
                "{\"engineering_spec\":{\"allowed_paths\":[\"tests/test_discount.py\",\"src/other.py\"],\"test_command\":\"rm -rf .\",\"max_fix_iterations\":99}}"
        );
        EngineeringTaskPolicy afterCkpt = policyRepository.findByTask_TaskId(taskId).orElseThrow();
        assertEquals(origHash, afterCkpt.getPolicyHash());
        assertEquals("[\"src/discount.py\"]", afterCkpt.getAllowedPathsJson());
        assertEquals("python -m unittest discover -s tests -v", afterCkpt.getValidationCommand());
        assertEquals(2, afterCkpt.getMaxFixIterations());

        // Policy update while running is rejected (409)
        assertThrows(ResponseStatusException.class, () ->
                engineeringPolicyService.updatePolicyByUserBeforeExecution(
                        testUser, taskId,
                        new EngineeringPolicyRequest(List.of("src/other.py"), List.of(), List.of("src/other.py"), "PYTHON_UNITTEST", null, 1, false, false, false)
                )
        );

        // 5. Real HTTP: out-of-policy file rejected (403)
        String otherHash = hashFile("src/other.py");
        HttpResponse<String> extraResp = postGuardedBatchHttp(Map.of(
                "projectId", testProject.getId(),
                "taskId", taskId,
                "workerId", "worker-r3",
                "idempotencyKey", "idem-extra",
                "edits", List.of(Map.of("relativeFilePath", "src/other.py", "newContent", "x=2\n", "expectedCurrentHash", otherHash))
        ));
        assertEquals(403, extraResp.statusCode());
        assertEquals(otherHash, hashFile("src/other.py"));

        // 6. Real HTTP: protected test file (including Windows case/backslash alias) rejected (403)
        String testHash = hashFile("tests/test_discount.py");
        HttpResponse<String> protResp = postGuardedBatchHttp(Map.of(
                "projectId", testProject.getId(),
                "taskId", taskId,
                "workerId", "worker-r3",
                "idempotencyKey", "idem-prot",
                "edits", List.of(Map.of("relativeFilePath", "TESTS\\TEST_DISCOUNT.PY", "newContent", "pass\n", "expectedCurrentHash", testHash))
        ));
        assertEquals(403, protResp.statusCode());
        assertEquals(testHash, hashFile("tests/test_discount.py"));

        // 7. Real HTTP: cross-project attempt rejected (403)
        HttpResponse<String> crossProjResp = postGuardedBatchHttp(Map.of(
                "projectId", otherProject.getId(),
                "taskId", taskId,
                "workerId", "worker-r3",
                "idempotencyKey", "idem-cross",
                "edits", List.of(Map.of("relativeFilePath", "src/discount.py", "newContent", "ok\n", "expectedCurrentHash", hashFile("src/discount.py")))
        ));
        assertEquals(403, crossProjResp.statusCode());

        // 8. Real HTTP: false policy.requiresApproval cannot downgrade APPROVAL_REQUIRED (409 until approved)
        String discHash = hashFile("src/discount.py");
        HttpResponse<String> unapprovedResp = postGuardedBatchHttp(Map.of(
                "projectId", testProject.getId(),
                "taskId", taskId,
                "workerId", "worker-r3",
                "idempotencyKey", "idem-unapproved-r13-12",
                "edits", List.of(Map.of("relativeFilePath", "src/discount.py", "newContent", "def apply_discount(p, d):\n    return p * (1 - d / 100.0)\n", "expectedCurrentHash", discHash))
        ));
        assertEquals(409, unapprovedResp.statusCode(), unapprovedResp.body());

        com.aiforge.backend.entity.ApprovalRequest approvedReq = new com.aiforge.backend.entity.ApprovalRequest();
        approvedReq.setApprovalId("ap-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        approvedReq.setTask(taskRepository.findByTaskIdAndUser_Id(taskId, testUser.getId()).orElseThrow());
        approvedReq.setUser(testUser);
        approvedReq.setActionType("apply_guarded_batch");
        approvedReq.setResourceOrDestination("src/discount.py");
        approvedReq.setActionPreview("Approve discount edit");
        approvedReq.setPayloadHash("0".repeat(64));
        approvedReq.setIdempotencyKey("idem-ap-" + taskId);
        approvedReq.setRiskLevel(com.aiforge.backend.entity.ApprovalRiskLevel.HIGH);
        approvedReq.setPolicyName("BALANCED_AUTONOMY");
        approvedReq.setNonceHash("1".repeat(64));
        approvedReq.setAuditHistoryJson("[]");
        approvedReq.setExecutionState("NOT_EXECUTED");
        approvedReq.setStatus(com.aiforge.backend.entity.ApprovalState.APPROVED);
        approvedReq.setRequiredConfirmations(1);
        approvedReq.setConfirmationStep(1);
        Instant apNow = Instant.now();
        approvedReq.setCreatedAt(apNow);
        approvedReq.setUpdatedAt(apNow);
        approvedReq.setDecidedAt(apNow);
        approvedReq.setExpiresAt(apNow.plusSeconds(900));
        approvedReq.setDecidedByUserId(testUser.getId());
        approvalRequestRepository.save(approvedReq);

        // 9. Real HTTP: allowed file succeeds (200) once approved
        HttpResponse<String> okResp = postGuardedBatchHttp(Map.of(
                "projectId", testProject.getId(),
                "taskId", taskId,
                "workerId", "worker-r3",
                "idempotencyKey", "idem-ok",
                "edits", List.of(Map.of("relativeFilePath", "src/discount.py", "newContent", "def apply_discount(p, d):\n    return p * (1 - d / 100.0)\n", "expectedCurrentHash", discHash))
        ));
        assertEquals(200, okResp.statusCode(), okResp.body());
        assertNotEquals(discHash, hashFile("src/discount.py"));
    }

    @Test
    void missingPolicyFailsClosedCommandValidationRejectsChainingAndInteractiveEditStillWorks() throws Exception {
        // 1. Task without EngineeringTaskPolicy fails closed on applyGuardedBatch
        AgentTask noPolicyTask = new AgentTask();
        noPolicyTask.setTaskId("no-pol-" + (System.nanoTime() % 1_000_000L));
        noPolicyTask.setUser(testUser);
        noPolicyTask.setProject(testProject);
        noPolicyTask.setGoal("Legacy task without policy");
        noPolicyTask.setTaskType("engineering");
        noPolicyTask.setStatus("running");
        noPolicyTask.setWorkerId("worker-nopol");
        Instant now = Instant.now();
        noPolicyTask.setCreatedAt(now);
        noPolicyTask.setUpdatedAt(now);
        noPolicyTask.setLeaseExpiresAt(now.plusSeconds(120));
        taskRepository.save(noPolicyTask);

        HttpResponse<String> noPolResp = postGuardedBatchHttp(Map.of(
                "projectId", testProject.getId(),
                "taskId", noPolicyTask.getTaskId(),
                "workerId", "worker-nopol",
                "idempotencyKey", "idem-nopol",
                "edits", List.of(Map.of("relativeFilePath", "src/discount.py", "newContent", "x=1\n", "expectedCurrentHash", hashFile("src/discount.py")))
        ));
        assertEquals(403, noPolResp.statusCode());

        // 2. Shell chaining, destructive commands, and unapproved package install rejected
        assertThrows(ResponseStatusException.class, () ->
                agentTaskService.startTask(
                        testUser, "Bad cmd", testProject.getId(), null, false,
                        "engineering", null, null, null,
                        new EngineeringPolicyRequest(List.of("src/discount.py"), List.of(), List.of("src/discount.py"), "PYTHON_UNITTEST", "python -m unittest && rm -rf /", 1, false, false, false)
                )
        );
        assertThrows(ResponseStatusException.class, () ->
                agentTaskService.startTask(
                        testUser, "Bad pkg", testProject.getId(), null, false,
                        "engineering", null, null, null,
                        new EngineeringPolicyRequest(List.of("src/discount.py"), List.of(), List.of("src/discount.py"), "PYTHON_UNITTEST", "pip install evil", 1, false, false, false)
                )
        );

        // 3. Interactive user-authorized batch (no taskId) retains existing behavior
        String discHash = hashFile("src/discount.py");
        CodeAgentController.GuardedBatchEditItem item = new CodeAgentController.GuardedBatchEditItem();
        item.setRelativeFilePath("src/discount.py");
        item.setNewContent("def apply_discount(p, d):\n    return p - (p * d / 100.0)\n");
        item.setExpectedCurrentHash(discHash);
        CodeAgentController.GuardedBatchEditRequest interactiveReq = new CodeAgentController.GuardedBatchEditRequest();
        interactiveReq.setProjectId(testProject.getId());
        interactiveReq.setEdits(List.of(item));
        var interactiveRes = codeAgentController.applyGuardedBatch(interactiveReq);
        assertTrue(interactiveRes.ok());
    }
}
