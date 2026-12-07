package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.dto.EngineeringPolicyRequest;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.ApprovalRequest;
import com.aiforge.backend.entity.ApprovalRiskLevel;
import com.aiforge.backend.entity.ApprovalState;
import com.aiforge.backend.entity.EngineeringTaskPolicy;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ApprovalRequestRepository;
import com.aiforge.backend.repository.EngineeringTaskPolicyRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 49G-R13.5: Disposable Testcontainers PostgreSQL integration tests for
 * POST /api/v1/agent-tasks/{taskId}/retry-proposal and retryEngineeringProposalFromFailure.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class EngineeringProposalRetryPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("eng_retry", true);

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
    @Autowired private EngineeringTaskPolicyRepository policyRepository;
    @Autowired private AgentTaskRepository taskRepository;
    @Autowired private AgentTaskActionRepository actionRepository;
    @Autowired private ApprovalRequestRepository approvalRequestRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private DataSource dataSource;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @TempDir
    Path tempProjectRoot;

    private User ownerUser;
    private User otherUser;
    private Project ownerProject;
    private String ownerJwt;
    private String otherJwt;
    private String pilotHash;

    @BeforeEach
    void setUp() throws Exception {
        String jdbcUrl = ISOLATED_DB.getJdbcUrl();
        assertFalse(jdbcUrl.contains("aiforge_vector"));
        assertFalse(jdbcUrl.contains(":5433"));

        DatabaseMigrationRunner.runMigrations(dataSource);

        ownerUser = userRepository.findByEmail("r135_owner@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("R135 Owner");
            u.setEmail("r135_owner@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        otherUser = userRepository.findByEmail("r135_other@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("R135 Other");
            u.setEmail("r135_other@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        ownerJwt = jwtService.generateToken(ownerUser.getEmail());
        otherJwt = jwtService.generateToken(otherUser.getEmail());

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(ownerUser.getEmail(), "n/a", List.of())
        );

        ownerProject = new Project();
        ownerProject.setName("R135 Pilot " + System.nanoTime());
        ownerProject.setProjectPath(tempProjectRoot.toAbsolutePath().normalize().toString());
        ownerProject.setUserEmail(ownerUser.getEmail());
        ownerProject = projectRepository.save(ownerProject);

        pilotHash = writeFile("pilot_app.py", "def add(a, b):\n    return a - b\n");
        writeFile("tests/test_pilot_app.py", "import unittest\n");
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

    private AgentTask createEngineeringTask(String status, String taskType, boolean withPolicy) throws Exception {
        Instant now = Instant.now();
        AgentTask task = new AgentTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setUser(ownerUser);
        task.setProject(ownerProject);
        task.setGoal("Fix pilot_app.py");
        task.setStatus(status);
        task.setTaskType(taskType);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task.setFinishedAt("failed".equals(status) || "completed".equals(status) || "cancelled".equals(status) ? now : null);
        task.setCurrentStep(3);
        task.setCheckpointJson("""
                {
                  "version": 1,
                  "browser_tab_id": 999,
                  "error": "tab_not_owned_by_task",
                  "engineering_delegation": {
                    "assigned_worker": "stale-worker",
                    "status": "failed",
                    "step49d": {
                      "stage": "APPROVAL_IF_REQUIRED",
                      "status": "failed",
                      "browser_tab_id": 999,
                      "stages_completed": [
                        "PROJECT_DISCOVERY",
                        "CONTEXT_COLLECTION",
                        "FRESHNESS_VALIDATION",
                        "EVIDENCE_COLLECTION",
                        "ROOT_CAUSE_ANALYSIS",
                        "IMPACT_ANALYSIS",
                        "EXECUTION_PLAN"
                      ]
                    }
                  }
                }
                """);
        task = taskRepository.save(task);

        if (withPolicy) {
            EngineeringPolicyRequest req = new EngineeringPolicyRequest(
                    List.of("pilot_app.py"),
                    List.of("tests/test_pilot_app.py"),
                    List.of("pilot_app.py"),
                    "PYTHON_UNITTEST",
                    "python -m unittest discover -s tests",
                    2,
                    true,
                    false,
                    false
            );
            engineeringPolicyService.createAndAuthorizePolicy(ownerUser, task, ownerProject, req);
        }

        AgentTaskAction diagAction = new AgentTaskAction();
        diagAction.setTask(task);
        diagAction.setAttempt(1);
        diagAction.setStep(2);
        diagAction.setCompleted(true);
        diagAction.setTool("run_evidence_diagnosis_stage");
        diagAction.setAction("diagnosis");
        diagAction.setSuccessful(true);
        diagAction.setResultStatus("diagnosis_completed");
        diagAction.setExecutionState("succeeded");
        diagAction.setCreatedAt(now);
        actionRepository.save(diagAction);

        return task;
    }

    private HttpResponse<String> postRetry(String taskId, String token, Map<String, Object> body) throws Exception {
        String json = body == null ? "{}" : objectMapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-tasks/" + taskId + "/retry-proposal"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void eligibleFailedEngineeringTaskRetriesSafelyAndPreservesInvariants() throws Exception {
        AgentTask cancelledTask = createEngineeringTask("cancelled", "engineering", true);
        AgentTask task = createEngineeringTask("failed", "engineering", true);
        EngineeringTaskPolicy beforePolicy = policyRepository.findByTask_TaskId(task.getTaskId()).orElseThrow();

        // 1, 2, 14, 15, 17: Eligible task retries, preserves IDs/policy/files/history/cancelled sibling, creates no approval
        HttpResponse<String> resp = postRetry(task.getTaskId(), ownerJwt, Map.of(
                "reason", "Recover after R13.4 browser ownership fix",
                "idempotencyKey", "retry-key-1",
                "expectedPolicyHash", beforePolicy.getPolicyHash()
        ));
        assertEquals(200, resp.statusCode(), resp.body());
        JsonNode json = objectMapper.readTree(resp.body());
        assertTrue(json.get("ok").asBoolean());
        assertEquals("queued", json.get("status").asText());
        assertFalse(json.get("idempotent_replay").asBoolean());
        assertEquals(beforePolicy.getPolicyHash(), json.get("policy_hash").asText());

        AgentTask updated = taskRepository.findById(task.getTaskId()).orElseThrow();
        assertEquals("queued", updated.getStatus());
        assertEquals(ownerProject.getId(), updated.getProject().getId());
        assertNull(updated.getWorkerId());
        assertNull(updated.getLeaseExpiresAt());
        assertNull(updated.getFinishedAt());

        JsonNode ckpt = objectMapper.readTree(updated.getCheckpointJson());
        assertTrue(ckpt.path("browser_tab_id").isMissingNode());
        assertTrue(ckpt.path("engineering_delegation").path("step49d").path("browser_tab_id").isMissingNode());
        assertTrue(ckpt.path("engineering_delegation").path("step49d").path("requires_freshness_revalidation").asBoolean());
        assertEquals(7, ckpt.path("engineering_delegation").path("step49d").path("stages_completed").size());

        // Policy unchanged, no approvals, files untouched, historical action preserved, cancelled task untouched
        EngineeringTaskPolicy afterPolicy = policyRepository.findByTask_TaskId(task.getTaskId()).orElseThrow();
        assertEquals(beforePolicy.getPolicyHash(), afterPolicy.getPolicyHash());
        assertTrue(approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).isEmpty());
        assertEquals(pilotHash, hashFile("pilot_app.py"));
        List<AgentTaskAction> actions = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId());
        assertEquals(2, actions.size());
        assertEquals("run_evidence_diagnosis_stage", actions.get(0).getTool());
        assertEquals("retry_proposal", actions.get(1).getTool());
        assertEquals("cancelled", taskRepository.findById(cancelledTask.getTaskId()).orElseThrow().getStatus());

        // 13: Duplicate idempotency key does not create duplicate audit actions
        HttpResponse<String> replay = postRetry(task.getTaskId(), ownerJwt, Map.of(
                "reason", "Recover after R13.4 browser ownership fix",
                "idempotencyKey", "retry-key-1"
        ));
        assertEquals(200, replay.statusCode(), replay.body());
        JsonNode replayJson = objectMapper.readTree(replay.body());
        assertTrue(replayJson.get("idempotent_replay").asBoolean());
        assertEquals(2, actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).size());

        // 16: Retried task still cannot bypass approval-before-apply for guarded batch
        HttpRequest batchReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/code-agent/apply-guarded-batch"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + ownerJwt)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of(
                        "projectId", ownerProject.getId(),
                        "taskId", task.getTaskId(),
                        "workerId", "bypass-worker",
                        "edits", List.of(Map.of(
                                "relativeFilePath", "pilot_app.py",
                                "expectedCurrentHash", pilotHash,
                                "newContent", "def add(a, b):\n    return a + b\n"
                        ))
                ))))
                .build();
        HttpResponse<String> batchResp = httpClient.send(batchReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(409, batchResp.statusCode(), batchResp.body());
        assertEquals(pilotHash, hashFile("pilot_app.py"));
    }

    @Test
    void rejectsIneligibleStatesOwnershipLeasesApprovalsAndPriorWrites() throws Exception {
        // 3: Non-engineering failed task
        AgentTask nonEng = createEngineeringTask("failed", "general", false);
        assertEquals(409, postRetry(nonEng.getTaskId(), ownerJwt, null).statusCode());

        // 4: Missing policy
        AgentTask noPolicy = createEngineeringTask("failed", "engineering", false);
        assertEquals(409, postRetry(noPolicy.getTaskId(), ownerJwt, null).statusCode());

        // 5: Wrong owner
        AgentTask wrongOwner = createEngineeringTask("failed", "engineering", true);
        assertEquals(403, postRetry(wrongOwner.getTaskId(), otherJwt, null).statusCode());

        // 6: Active lease
        AgentTask activeLease = createEngineeringTask("failed", "engineering", true);
        activeLease.setWorkerId("w-active");
        activeLease.setLeaseExpiresAt(Instant.now().plusSeconds(120));
        taskRepository.save(activeLease);
        assertEquals(409, postRetry(activeLease.getTaskId(), ownerJwt, null).statusCode());

        // 7: Pending or approved authorization
        AgentTask pendingAppTask = createEngineeringTask("failed", "engineering", true);
        ApprovalRequest ar = new ApprovalRequest();
        ar.setApprovalId(UUID.randomUUID().toString());
        ar.setTask(pendingAppTask);
        ar.setUser(ownerUser);
        ar.setActionType("apply_guarded_batch");
        ar.setResourceOrDestination("pilot_app.py");
        ar.setActionPreview("edit");
        ar.setPayloadHash("abc");
        ar.setRiskLevel(ApprovalRiskLevel.HIGH);
        ar.setStatus(ApprovalState.PENDING);
        ar.setIdempotencyKey("test-app-" + UUID.randomUUID());
        ar.setPolicyName("engineering_guarded_batch");
        ar.setNonceHash("0".repeat(64));
        ar.setAuditHistoryJson("[]");
        ar.setUpdatedAt(Instant.now());
        ar.setExpiresAt(Instant.now().plusSeconds(300));
        ar.setCreatedAt(Instant.now());
        approvalRequestRepository.save(ar);
        assertEquals(409, postRetry(pendingAppTask.getTaskId(), ownerJwt, null).statusCode());

        ar.setStatus(ApprovalState.APPROVED);
        approvalRequestRepository.save(ar);
        assertEquals(409, postRetry(pendingAppTask.getTaskId(), ownerJwt, null).statusCode());

        // 8: Previously applied guarded batch
        AgentTask appliedTask = createEngineeringTask("failed", "engineering", true);
        AgentTaskAction batchAct = new AgentTaskAction();
        batchAct.setTask(appliedTask);
        batchAct.setAttempt(1);
        batchAct.setStep(4);
        batchAct.setCompleted(true);
        batchAct.setTool("apply_guarded_batch");
        batchAct.setAction("batch_edit");
        batchAct.setSuccessful(true);
        batchAct.setResultStatus("batch_applied");
        batchAct.setExecutionState("succeeded");
        batchAct.setCreatedAt(Instant.now());
        actionRepository.save(batchAct);
        assertEquals(409, postRetry(appliedTask.getTaskId(), ownerJwt, null).statusCode());

        // 9: Unresolved action state (outcome_unknown)
        AgentTask unknownTask = createEngineeringTask("failed", "engineering", true);
        AgentTaskAction unkAct = new AgentTaskAction();
        unkAct.setTask(unknownTask);
        unkAct.setAttempt(1);
        unkAct.setStep(4);
        unkAct.setCompleted(false);
        unkAct.setTool("apply_guarded_batch");
        unkAct.setAction("batch_edit");
        unkAct.setSuccessful(false);
        unkAct.setResultStatus("unknown");
        unkAct.setExecutionState("outcome_unknown");
        unkAct.setCreatedAt(Instant.now());
        actionRepository.save(unkAct);
        assertEquals(409, postRetry(unknownTask.getTaskId(), ownerJwt, null).statusCode());

        // 10: Invalid project ownership
        AgentTask badProjTask = createEngineeringTask("failed", "engineering", true);
        ownerProject.setUserEmail(otherUser.getEmail());
        projectRepository.save(ownerProject);
        assertEquals(403, postRetry(badProjTask.getTaskId(), ownerJwt, null).statusCode());
        ownerProject.setUserEmail(ownerUser.getEmail());
        projectRepository.save(ownerProject);

        // 11: Completed / cancelled / running tasks rejected
        assertEquals(409, postRetry(createEngineeringTask("completed", "engineering", true).getTaskId(), ownerJwt, null).statusCode());
        assertEquals(409, postRetry(createEngineeringTask("cancelled", "engineering", true).getTaskId(), ownerJwt, null).statusCode());
        assertEquals(409, postRetry(createEngineeringTask("running", "engineering", true).getTaskId(), ownerJwt, null).statusCode());
    }

    @Test
    void concurrentRetryAttemptsYieldSingleTransition() throws Exception {
        AgentTask task = createEngineeringTask("failed", "engineering", true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                gate.await();
                return postRetry(task.getTaskId(), ownerJwt, Map.of(
                        "reason", "concurrent-" + idx,
                        "idempotencyKey", "concurrent-key-" + idx
                )).statusCode();
            }));
        }
        gate.countDown();
        List<Integer> codes = new ArrayList<>();
        for (Future<Integer> f : futures) {
            codes.add(f.get());
        }
        pool.shutdownNow();
        assertTrue(codes.contains(200), "Expected one 200 OK, got " + codes);
        assertTrue(codes.contains(409), "Expected one 409 Conflict, got " + codes);
    }

    @Test
    void reconcileSubmissionOutcomeEnforcesEvidenceIdempotencyAndSafety() throws Exception {
        String pHash = "a".repeat(64);
        AgentTask task = createEngineeringTask("waiting_user", "engineering", true);
        task.setCheckpointJson("""
                {
                  "version": 1,
                  "submitted_prompts": {
                    "%s": {
                      "state": "SUBMISSION_UNVERIFIED",
                      "status": "submission_unverified",
                      "prompt_hash": "%s",
                      "tabId": 777
                    }
                  }
                }
                """.formatted(pHash, pHash));
        taskRepository.save(task);

        // Wrong owner rejected (403)
        HttpResponse<String> wrongOwner = postReconcile(task.getTaskId(), otherJwt, Map.of(
                "promptHash", pHash,
                "outcome", "STILL_UNCERTAIN"
        ));
        assertEquals(403, wrongOwner.statusCode());

        // CONFIRMED_SUBMITTED without browserEvidence or reviewedConfirmation+note rejected (409)
        HttpResponse<String> noEvidence = postReconcile(task.getTaskId(), ownerJwt, Map.of(
                "promptHash", pHash,
                "outcome", "CONFIRMED_SUBMITTED",
                "reviewedConfirmation", false
        ));
        assertEquals(409, noEvidence.statusCode());

        // STILL_UNCERTAIN keeps task waiting_user and creates no approval
        HttpResponse<String> stillUncertain = postReconcile(task.getTaskId(), ownerJwt, Map.of(
                "promptHash", pHash,
                "outcome", "STILL_UNCERTAIN",
                "idempotencyKey", "rec-uncertain-1"
        ));
        assertEquals(200, stillUncertain.statusCode(), stillUncertain.body());
        assertEquals("waiting_user", taskRepository.findById(task.getTaskId()).orElseThrow().getStatus());
        assertTrue(approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).isEmpty());

        // CONFIRMED_SUBMITTED with reviewedConfirmation + note queues task and is idempotent
        HttpResponse<String> confirmed = postReconcile(task.getTaskId(), ownerJwt, Map.of(
                "promptHash", pHash,
                "outcome", "CONFIRMED_SUBMITTED",
                "reviewedConfirmation", true,
                "reviewNote", "User saw prompt in ChatGPT tab 777",
                "idempotencyKey", "rec-confirm-1"
        ));
        assertEquals(200, confirmed.statusCode(), confirmed.body());
        AgentTask queued = taskRepository.findById(task.getTaskId()).orElseThrow();
        assertEquals("queued", queued.getStatus());
        assertTrue(approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).isEmpty());
        assertEquals(pilotHash, hashFile("pilot_app.py"));

        int actionCountBeforeReplay = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).size();
        HttpResponse<String> replay = postReconcile(task.getTaskId(), ownerJwt, Map.of(
                "promptHash", pHash,
                "outcome", "CONFIRMED_SUBMITTED",
                "reviewedConfirmation", true,
                "reviewNote", "User saw prompt in ChatGPT tab 777",
                "idempotencyKey", "rec-confirm-1"
        ));
        assertEquals(200, replay.statusCode());
        assertTrue(objectMapper.readTree(replay.body()).get("idempotent_replay").asBoolean());
        assertEquals(actionCountBeforeReplay, actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).size());
    }

    private HttpResponse<String> postReconcile(String taskId, String token, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-tasks/" + taskId + "/reconcile-submission"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postRecoverLegacy(String taskId, String token, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-tasks/" + taskId + "/recover-legacy-response"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void recoverLegacyProposalResponseValidatesStrictlyAndCreatesSinglePendingApproval() throws Exception {
        AgentTask task = createEngineeringTask("failed", "engineering", true);
        EngineeringTaskPolicy policy = policyRepository.findByTask_TaskId(task.getTaskId()).orElseThrow();
        long initialProjects = projectRepository.count();
        long initialTasks = taskRepository.count();

        String validJson = objectMapper.writeValueAsString(Map.of(
                "rationale", "Implement whitespace normalization using split() and join().",
                "edits", List.of(Map.of(
                        "relativeFilePath", "pilot_app.py",
                        "newContent", "def normalize_label(value: str) -> str:\n    return \" \".join(value.split()).lower()\n",
                        "reason", "Dependency-free normalization"
                ))
        ));

        // Wrong user rejected (403)
        assertEquals(403, postRecoverLegacy(task.getTaskId(), otherJwt, Map.of(
                "rawProposalJson", validJson,
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-wrong-user"
        )).statusCode());

        // Malformed JSON rejected (400)
        assertEquals(400, postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", "{not valid json",
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-bad-json"
        )).statusCode());

        // Wrong file path rejected (409)
        String wrongPathJson = objectMapper.writeValueAsString(Map.of(
                "rationale", "Wrong path",
                "edits", List.of(Map.of("relativeFilePath", "other.py", "newContent", "x=1\n"))
        ));
        assertEquals(409, postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", wrongPathJson,
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-wrong-path"
        )).statusCode());

        // Protected file edit rejected (409)
        String protectedJson = objectMapper.writeValueAsString(Map.of(
                "rationale", "Protected path",
                "edits", List.of(Map.of("relativeFilePath", "tests/test_pilot_app.py", "newContent", "# hacked\n"))
        ));
        assertEquals(409, postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", protectedJson,
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-prot-path"
        )).statusCode());

        // Mismatched policy hash rejected (409)
        assertEquals(409, postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", validJson,
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-bad-pol",
                "expectedPolicyHash", "0".repeat(64)
        )).statusCode());

        // Missing policy rejected (409)
        AgentTask noPolTask = createEngineeringTask("failed", "engineering", false);
        assertEquals(409, postRecoverLegacy(noPolTask.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", validJson,
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-no-pol"
        )).statusCode());
        initialTasks = taskRepository.count();
        initialProjects = projectRepository.count();

        // Changed source hash rejected (409)
        assertEquals(409, postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", validJson,
                "reviewedConfirmation", true,
                "reviewNote", "Reviewed",
                "idempotencyKey", "leg-stale-src",
                "expectedFileHashes", Map.of("pilot_app.py", "f".repeat(64))
        )).statusCode());

        // Valid recovery succeeds, preserves history/files/counts, creates 1 PENDING approval
        HttpResponse<String> okResp = postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", validJson,
                "reviewedConfirmation", true,
                "reviewNote", "User copied existing ChatGPT proposal",
                "idempotencyKey", "leg-ok-1",
                "expectedPolicyHash", policy.getPolicyHash(),
                "expectedFileHashes", Map.of("pilot_app.py", pilotHash)
        ));
        assertEquals(200, okResp.statusCode(), okResp.body());
        JsonNode okJson = objectMapper.readTree(okResp.body());
        assertTrue(okJson.get("ok").asBoolean());
        assertEquals("waiting_user", okJson.get("status").asText());
        assertEquals("user_reviewed_manual_chatgpt_response", okJson.get("provenance").asText());
        String approvalId = okJson.get("approval_id").asText();
        assertFalse(approvalId.isBlank());
        assertEquals(pilotHash, okJson.path("trusted_file_hashes").path("pilot_app.py").asText());

        // Duplicate reconciliation is idempotent
        int actionCount = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).size();
        HttpResponse<String> replay = postRecoverLegacy(task.getTaskId(), ownerJwt, Map.of(
                "rawProposalJson", validJson,
                "reviewedConfirmation", true,
                "reviewNote", "User copied existing ChatGPT proposal",
                "idempotencyKey", "leg-ok-1"
        ));
        assertEquals(200, replay.statusCode());
        assertTrue(objectMapper.readTree(replay.body()).get("idempotent_replay").asBoolean());
        assertEquals(actionCount, actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).size());
        assertEquals(1, approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).size());

        // No new project/task created, no file modified, historical diagnosis action preserved
        assertEquals(initialProjects, projectRepository.count());
        assertEquals(initialTasks, taskRepository.count());
        assertEquals(pilotHash, hashFile("pilot_app.py"));
        assertEquals("run_evidence_diagnosis_stage", actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(task.getTaskId(), ownerUser.getId()).get(0).getTool());

        // Approval cannot authorize a different payload hash
        HttpRequest approveMismatch = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-tasks/" + task.getTaskId() + "/approvals/" + approvalId + "/approve"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + ownerJwt)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of(
                        "expectedPayloadHash", "0".repeat(64),
                        "note", "mismatched"
                ))))
                .build();
        HttpResponse<String> mismatchResp = httpClient.send(approveMismatch, HttpResponse.BodyHandlers.ofString());
        assertFalse(objectMapper.readTree(mismatchResp.body()).path("ok").asBoolean(true));
        assertEquals(com.aiforge.backend.entity.ApprovalState.PENDING,
                approvalRequestRepository.findById(approvalId).orElseThrow().getStatus());
    }
}
