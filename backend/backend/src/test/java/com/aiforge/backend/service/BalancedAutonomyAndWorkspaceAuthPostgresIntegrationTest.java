package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AutonomyMode;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Disposable Testcontainers PostgreSQL integration tests for:
 * - BALANCED_AUTONOMY default mode and centralized action classification
 * - Workspace session task authorization and queue isolation
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BalancedAutonomyAndWorkspaceAuthPostgresIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("balanced_autonomy", true);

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
    @Autowired private AutonomyClassificationService autonomyClassificationService;
    @Autowired private DataSource dataSource;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @TempDir
    Path tempProjectRoot;

    private User testUser;
    private Project testProject;
    private String jwt;

    @BeforeEach
    void setUp() throws Exception {
        assertFalse(ISOLATED_DB.getJdbcUrl().contains("aiforge_vector"));
        assertFalse(ISOLATED_DB.getJdbcUrl().contains(":5433"));
        DatabaseMigrationRunner.runMigrations(dataSource);

        testUser = userRepository.findByEmail("balanced_autonomy@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Balanced Autonomy Tester");
            u.setEmail("balanced_autonomy@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        jwt = jwtService.generateToken(testUser.getEmail());

        testProject = new Project();
        testProject.setName("Autonomy Project " + System.nanoTime());
        testProject.setProjectPath(tempProjectRoot.toAbsolutePath().normalize().toString());
        testProject.setUserEmail(testUser.getEmail());
        testProject = projectRepository.save(testProject);
    }

    private AgentTask createTask(String status) {
        Instant now = Instant.now();
        AgentTask t = new AgentTask();
        t.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        t.setUser(testUser);
        t.setProject(testProject);
        t.setGoal("Test task " + status);
        t.setStatus(status);
        t.setTaskType("engineering");
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        return taskRepository.save(t);
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + jwt)
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : objectMapper.writeValueAsString(body)))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + jwt)
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void balancedAutonomyDefaultAndActionClassificationFailClosed() throws Exception {
        assertEquals(AutonomyMode.BALANCED_AUTONOMY, autonomyClassificationService.getDefaultMode());

        HttpResponse<String> autoResp = get("/api/v1/workspace/autonomy");
        assertEquals(200, autoResp.statusCode());
        assertEquals("BALANCED_AUTONOMY", objectMapper.readTree(autoResp.body()).get("mode").asText());

        // AUTO_EXECUTE
        HttpResponse<String> readCls = post("/api/v1/workspace/autonomy/classify", Map.of(
                "tool", "screen_read", "action", "read_page_content"
        ));
        assertEquals("AUTO_EXECUTE", objectMapper.readTree(readCls.body()).get("tier").asText());

        // APPROVAL_REQUIRED
        HttpResponse<String> batchCls = post("/api/v1/workspace/autonomy/classify", Map.of(
                "tool", "apply_guarded_batch", "action", "batch_edit"
        ));
        assertEquals("APPROVAL_REQUIRED", objectMapper.readTree(batchCls.body()).get("tier").asText());

        // EXPLICIT_PERMISSION_REQUIRED
        HttpResponse<String> payCls = post("/api/v1/workspace/autonomy/classify", Map.of(
                "tool", "payment", "action", "checkout"
        ));
        assertEquals("EXPLICIT_PERMISSION_REQUIRED", objectMapper.readTree(payCls.body()).get("tier").asText());

        // Unknown action fails closed to APPROVAL_REQUIRED
        HttpResponse<String> unkCls = post("/api/v1/workspace/autonomy/classify", Map.of(
                "tool", "unknown_custom_tool", "action", "mystery_op"
        ));
        assertEquals("APPROVAL_REQUIRED", objectMapper.readTree(unkCls.body()).get("tier").asText());
    }

    @Test
    void workspaceSessionRestrictsWorkerClaimsToAuthorizedTasksOnly() throws Exception {
        AgentTask unrelatedQueued = createTask("queued");
        AgentTask authorizedQueued = createTask("queued");
        AgentTask completedTask = createTask("completed");

        // Start workspace session
        HttpResponse<String> startRes = post("/api/v1/workspace/session/start", null);
        assertEquals(200, startRes.statusCode());
        String sessionId = objectMapper.readTree(startRes.body()).get("session_id").asText();
        assertFalse(sessionId.isBlank());

        // Terminal task cannot be authorized (409)
        assertEquals(409, post("/api/v1/workspace/session/authorize-task/" + completedTask.getTaskId(),
                Map.of("sessionId", sessionId)).statusCode());

        // Before authorizing any task, worker in workspace session stays idle (no_task) even though queued tasks exist
        HttpResponse<String> idleClaim = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-scoped-1",
                "leaseSeconds", 60,
                "workspaceSessionId", sessionId
        ));
        assertEquals(200, idleClaim.statusCode());
        assertEquals("no_task", objectMapper.readTree(idleClaim.body()).get("status").asText());

        // Authorize ONLY authorizedQueued
        HttpResponse<String> authRes = post("/api/v1/workspace/session/authorize-task/" + authorizedQueued.getTaskId(),
                Map.of("sessionId", sessionId));
        assertEquals(200, authRes.statusCode());

        // Worker claims ONLY authorizedQueued, leaving unrelatedQueued untouched
        HttpResponse<String> claimRes = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-scoped-1",
                "leaseSeconds", 60,
                "workspaceSessionId", sessionId
        ));
        assertEquals(200, claimRes.statusCode());
        JsonNode claimJson = objectMapper.readTree(claimRes.body());
        assertEquals("claimed", claimJson.get("status").asText());
        assertEquals(authorizedQueued.getTaskId(), claimJson.get("task").get("task_id").asText());
        assertEquals("queued", taskRepository.findById(unrelatedQueued.getTaskId()).orElseThrow().getStatus());

        // Stopping session revokes authorization and fails closed (403 workspace_session_required)
        assertEquals(200, post("/api/v1/workspace/session/stop", Map.of("sessionId", sessionId)).statusCode());
        HttpResponse<String> revokedClaim = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-scoped-1",
                "leaseSeconds", 60,
                "workspaceSessionId", sessionId
        ));
        assertEquals(403, revokedClaim.statusCode());
        assertEquals("workspace_session_required", objectMapper.readTree(revokedClaim.body()).get("status").asText());
        assertEquals("queued", taskRepository.findById(unrelatedQueued.getTaskId()).orElseThrow().getStatus());
    }

    @Test
    void missingInvalidOrCrossUserWorkspaceSessionFailsClosedOnClaimAndWorkerStart() throws Exception {
        AgentTask queued = createTask("queued");

        // 1. Missing workspaceSessionId -> 403 workspace_session_required
        HttpResponse<String> missingClaim = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-unauth-1",
                "leaseSeconds", 60
        ));
        assertEquals(403, missingClaim.statusCode());
        assertEquals("workspace_session_required", objectMapper.readTree(missingClaim.body()).get("status").asText());

        // 2. Blank workspaceSessionId -> 403 workspace_session_required
        HttpResponse<String> blankClaim = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-unauth-1",
                "leaseSeconds", 60,
                "workspaceSessionId", "   "
        ));
        assertEquals(403, blankClaim.statusCode());
        assertEquals("workspace_session_required", objectMapper.readTree(blankClaim.body()).get("status").asText());

        // 3. Unknown workspaceSessionId -> 403 workspace_session_required
        HttpResponse<String> unknownClaim = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-unauth-1",
                "leaseSeconds", 60,
                "workspaceSessionId", "non-existent-session"
        ));
        assertEquals(403, unknownClaim.statusCode());
        assertEquals("workspace_session_required", objectMapper.readTree(unknownClaim.body()).get("status").asText());

        // 4. Another user's active session -> 403 workspace_session_required
        User otherUser = userRepository.findByEmail("other_autonomy@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Other Tester");
            u.setEmail("other_autonomy@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        String otherJwt = jwtService.generateToken(otherUser.getEmail());
        HttpRequest otherStartReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/workspace/session/start"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + otherJwt)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> otherStartRes = httpClient.send(otherStartReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, otherStartRes.statusCode());
        String otherSessionId = objectMapper.readTree(otherStartRes.body()).get("session_id").asText();

        HttpResponse<String> crossUserClaim = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-unauth-1",
                "leaseSeconds", 60,
                "workspaceSessionId", otherSessionId
        ));
        assertEquals(403, crossUserClaim.statusCode());
        assertEquals("workspace_session_required", objectMapper.readTree(crossUserClaim.body()).get("status").asText());
        assertEquals("queued", taskRepository.findById(queued.getTaskId()).orElseThrow().getStatus());

        // 5. Worker start without workspaceSessionId -> 403 workspace_session_required
        HttpResponse<String> workerStartMissing = post("/api/v1/voice-bridge/worker/start", Map.of());
        assertEquals(403, workerStartMissing.statusCode());
        assertEquals("workspace_session_required", objectMapper.readTree(workerStartMissing.body()).get("status").asText());
    }

    @Test
    void workerTokenCannotApproveOrRejectAndProtectedWorkerActionRequiresApproval() throws Exception {
        AgentTask task = createTask("queued");
        HttpResponse<String> startRes = post("/api/v1/workspace/session/start", null);
        String sessionId = objectMapper.readTree(startRes.body()).get("session_id").asText();
        assertEquals(200, post("/api/v1/workspace/session/authorize-task/" + task.getTaskId(),
                Map.of("sessionId", sessionId)).statusCode());

        HttpResponse<String> claimRes = post("/api/v1/agent-tasks/worker/claim", Map.of(
                "workerId", "w-enforce-1",
                "leaseSeconds", 60,
                "workspaceSessionId", sessionId
        ));
        assertEquals("claimed", objectMapper.readTree(claimRes.body()).get("status").asText());

        // Worker-scoped JWT minting check
        String workerJwt = jwtService.generateWorkerToken(testUser.getEmail());
        assertEquals("worker", jwtService.extractTokenScope(workerJwt));

        // Recording a protected action (apply_guarded_batch) without an approved request is rejected (400/409)
        HttpResponse<String> unapprovedAction = post("/api/v1/agent-tasks/" + task.getTaskId() + "/worker/actions", Map.of(
                "workerId", "w-enforce-1",
                "toolName", "apply_guarded_batch",
                "actionName", "batch_edit",
                "idempotencyKey", "idem-unapproved-1",
                "actionResult", "started",
                "target", "pilot_app.py"
        ));
        assertTrue(unapprovedAction.statusCode() >= 400, "Protected action without approval must be rejected");

        // Prepare approval as worker
        HttpResponse<String> prepRes = post("/api/v1/agent-tasks/" + task.getTaskId() + "/approvals", Map.of(
                "actionType", "apply_guarded_batch",
                "resourceOrDestination", "pilot_app.py",
                "actionPreview", "Apply edit",
                "payload", Map.of("file", "pilot_app.py"),
                "idempotencyKey", "prep-worker-block-1",
                "riskLevel", "HIGH",
                "ttlSeconds", 900
        ));
        assertEquals(200, prepRes.statusCode());
        JsonNode prepJson = objectMapper.readTree(prepRes.body());
        String approvalId = prepJson.get("approval").get("approval_id").asText();
        String payloadHash = prepJson.get("approval").get("payload_hash").asText();

        // Worker-scoped JWT MUST be rejected with 403 worker_cannot_approve on approve and reject
        HttpRequest workerApproveReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-tasks/" + task.getTaskId() + "/approvals/" + approvalId + "/approve"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + workerJwt)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of("expectedPayloadHash", payloadHash))))
                .build();
        HttpResponse<String> workerApproveRes = httpClient.send(workerApproveReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, workerApproveRes.statusCode());
        assertTrue(workerApproveRes.body().contains("worker_cannot_approve"));

        HttpRequest workerRejectReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/agent-tasks/" + task.getTaskId() + "/approvals/" + approvalId + "/reject"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + workerJwt)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> workerRejectRes = httpClient.send(workerRejectReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, workerRejectRes.statusCode());
        assertTrue(workerRejectRes.body().contains("worker_cannot_approve"));

        // Worker-scoped JWT MUST be denied user-only recovery, session, and worker-start endpoints (403)
        for (String userOnlyPath : java.util.List.of(
                "/api/v1/agent-tasks/" + task.getTaskId() + "/recover-legacy-response",
                "/api/v1/agent-tasks/" + task.getTaskId() + "/reconcile-submission",
                "/api/v1/agent-tasks/" + task.getTaskId() + "/retry-proposal",
                "/api/v1/workspace/session/start",
                "/api/v1/workspace/session/authorize-task/" + task.getTaskId(),
                "/api/v1/voice-bridge/worker/start"
        )) {
            HttpRequest deniedReq = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + userOnlyPath))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + workerJwt)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> deniedRes = httpClient.send(deniedReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(403, deniedRes.statusCode(), "Expected 403 for worker token on " + userOnlyPath);
        }

        // Real user JWT CAN approve
        HttpResponse<String> userApproveRes = post("/api/v1/agent-tasks/" + task.getTaskId() + "/approvals/" + approvalId + "/approve",
                Map.of("expectedPayloadHash", payloadHash, "note", "Human approved"));
        assertEquals(200, userApproveRes.statusCode());
        assertEquals("approved", objectMapper.readTree(userApproveRes.body()).get("status").asText());
    }

    @Test
    void screenFrameBridgeEnforcesSessionOwnershipCorrelationAndReplayProtection() throws Exception {
        HttpResponse<String> startRes = post("/api/v1/workspace/session/start", null);
        assertEquals(200, startRes.statusCode());
        String sessionId = objectMapper.readTree(startRes.body()).get("session_id").asText();

        // Worker-scoped JWT cannot access screen-frame endpoints (403)
        String workerJwt = jwtService.generateWorkerToken(testUser.getEmail());
        HttpRequest workerScreenReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/voice-bridge/screen-frame/request"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + workerJwt)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of(
                        "workspaceSessionId", sessionId,
                        "correlationId", "corr-worker-deny"
                ))))
                .build();
        assertEquals(403, httpClient.send(workerScreenReq, HttpResponse.BodyHandlers.ofString()).statusCode());

        // Start a background /screen-frame/request call that awaits browser submission
        java.util.concurrent.CompletableFuture<HttpResponse<String>> requestFuture =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return post("/api/v1/voice-bridge/screen-frame/request", Map.of(
                                "workspaceSessionId", sessionId,
                                "correlationId", "corr-e2e-frame-1",
                                "timeoutSeconds", 5
                        ));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });

        // Poll /screen-frame/pending until request appears
        String requestId = "";
        for (int i = 0; i < 20; i++) {
            HttpResponse<String> pendingRes = get("/api/v1/voice-bridge/screen-frame/pending?workspaceSessionId=" + sessionId);
            assertEquals(200, pendingRes.statusCode());
            JsonNode pj = objectMapper.readTree(pendingRes.body());
            if (pj.path("pending").asBoolean()) {
                requestId = pj.path("request_id").asText();
                assertEquals("corr-e2e-frame-1", pj.path("correlation_id").asText());
                break;
            }
            Thread.sleep(50);
        }
        assertFalse(requestId.isBlank(), "Pending screen-frame request must appear");

        // Cross-user submission is rejected (403)
        User otherUser = userRepository.findByEmail("other_autonomy@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Other Tester");
            u.setEmail("other_autonomy@aiforge.com");
            u.setPassword("hashed-test-password");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        String otherJwt = jwtService.generateToken(otherUser.getEmail());
        HttpRequest crossSubmit = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/voice-bridge/screen-frame/submit"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + otherJwt)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of(
                        "workspaceSessionId", sessionId,
                        "requestId", requestId,
                        "correlationId", "corr-e2e-frame-1",
                        "ok", true,
                        "mimeType", "image/jpeg",
                        "width", 1280,
                        "height", 720,
                        "frameBase64", java.util.Base64.getEncoder().encodeToString("mock-jpeg".getBytes())
                ))))
                .build();
        assertEquals(403, httpClient.send(crossSubmit, HttpResponse.BodyHandlers.ofString()).statusCode());

        // Authorized user submits valid JPEG frame
        String mockB64 = java.util.Base64.getEncoder().encodeToString("mock-jpeg-frame-bytes".getBytes());
        HttpResponse<String> submitRes = post("/api/v1/voice-bridge/screen-frame/submit", Map.of(
                "workspaceSessionId", sessionId,
                "requestId", requestId,
                "correlationId", "corr-e2e-frame-1",
                "ok", true,
                "mimeType", "image/jpeg",
                "width", 1280,
                "height", 720,
                "frameBase64", mockB64
        ));
        assertEquals(200, submitRes.statusCode());
        assertEquals("frame_accepted", objectMapper.readTree(submitRes.body()).get("status").asText());

        // Request future completes with exact frame payload
        HttpResponse<String> completedReq = requestFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(200, completedReq.statusCode());
        JsonNode rj = objectMapper.readTree(completedReq.body());
        assertTrue(rj.path("ok").asBoolean());
        assertEquals(mockB64, rj.path("frame_base64").asText());
        assertEquals(1280, rj.path("width").asInt());

        // Ack delivery -> pending reports FRAME_DELIVERED
        HttpResponse<String> ackRes = post("/api/v1/voice-bridge/screen-frame/ack", Map.of(
                "workspaceSessionId", sessionId,
                "requestId", requestId,
                "correlationId", "corr-e2e-frame-1",
                "delivered", true
        ));
        assertEquals(200, ackRes.statusCode());
        assertEquals("FRAME_DELIVERED", objectMapper.readTree(ackRes.body()).get("delivery_status").asText());

        // Stopped/stale session rejects /screen-frame/request and /pending (403)
        assertEquals(200, post("/api/v1/workspace/session/stop", Map.of("sessionId", sessionId)).statusCode());
        assertEquals(403, post("/api/v1/voice-bridge/screen-frame/request", Map.of(
                "workspaceSessionId", sessionId,
                "correlationId", "corr-stale"
        )).statusCode());
        assertEquals(403, get("/api/v1/voice-bridge/screen-frame/pending?workspaceSessionId=" + sessionId).statusCode());
    }
}
