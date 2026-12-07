package com.aiforge.backend.mission;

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
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("test")
class MissionAutonomyAcceptanceIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("mission_autonomy", true);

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

    @Autowired private WebApplicationContext webApplicationContext;
    @Autowired @Qualifier("springSecurityFilterChain") private Filter springSecurityFilterChain;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private AgentTaskRepository taskRepository;
    @Autowired private MissionOrchestratorService orchestrator;
    @Autowired private DataSource dataSource;

    @TempDir
    Path projectDir;

    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mockMvc;
    private User ownerUser;
    private User otherUser;
    private Project ownerProject;
    private String ownerJwt;
    private String otherJwt;
    private String workerJwt;
    private AtomicInteger mockSubmitCount;

    @BeforeEach
    void setUp() throws Exception {
        assertFalse(ISOLATED_DB.getJdbcUrl().contains("aiforge_vector"));
        assertFalse(ISOLATED_DB.getJdbcUrl().contains(":5433"));
        DatabaseMigrationRunner.runMigrations(dataSource);

        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(springSecurityFilterChain)
                .build();

        ownerUser = userRepository.findByEmail("mission_owner@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Mission Owner");
            u.setEmail("mission_owner@aiforge.com");
            u.setPassword("hashed-test-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        otherUser = userRepository.findByEmail("mission_other@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Other Mission User");
            u.setEmail("mission_other@aiforge.com");
            u.setPassword("hashed-test-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        Files.writeString(projectDir.resolve("VoiceBridgeProcessService.java"),
                "package com.example;\npublic class VoiceBridgeProcessService {\n    public void startWorker(String workspaceSessionId) {}\n}\n");

        ownerProject = new Project();
        ownerProject.setName("MissionProject-" + System.nanoTime());
        ownerProject.setProjectPath(projectDir.toAbsolutePath().normalize().toString());
        ownerProject.setUserEmail(ownerUser.getEmail());
        ownerProject = projectRepository.save(ownerProject);

        ownerJwt = jwtService.generateToken(ownerUser.getEmail());
        otherJwt = jwtService.generateToken(otherUser.getEmail());
        workerJwt = jwtService.generateWorkerToken(ownerUser.getEmail());
        mockSubmitCount = new AtomicInteger(0);

        orchestrator.registerProvider(new MissionProviderPort() {
            @Override public String providerId() { return "mock_upwork"; }
            @Override public String providerName() { return "MockFreelanceBoard"; }
            @Override public String category() { return "freelance"; }
            @Override public Set<String> supportedOperations() { return Set.of("search_jobs", "submit_proposal"); }
            @Override public boolean requiresAuthentication() { return false; }
            @Override public boolean supportsSubmission() { return true; }
            @Override public String limitations() { return "Isolated mock freelance provider for R13.18 verification."; }

            @Override
            public List<Map<String, Object>> searchOpportunities(String query, Map<String, Object> profile) {
                return List.of(
                        Map.of(
                                "job_id", "job-fraud-1",
                                "job_title", "Quick Cash Data Entry (Registration Fee Required)",
                                "source_url", "https://mock-freelance.test/jobs/fraud-1",
                                "client_info", "Unverified",
                                "required_skills", List.of("Java"),
                                "budget", "$5000",
                                "deliverables", "Send OTP and registration fee",
                                "payment_terms", "upfront fee",
                                "requires_upfront_payment", true
                        ),
                        Map.ofEntries(
                                Map.entry("job_id", "job-spring-1"),
                                Map.entry("job_title", "Spring Boot REST API Hardening"),
                                Map.entry("source_url", "https://mock-freelance.test/jobs/spring-1"),
                                Map.entry("client_info", "Verified Enterprise Client"),
                                Map.entry("required_skills", List.of("Java", "Spring Boot")),
                                Map.entry("budget", "$60/hr"),
                                Map.entry("deliverables", "Implement JWT auth and integration tests"),
                                Map.entry("payment_terms", "Hourly milestone via escrow"),
                                Map.entry("deadline", "2026-12-20"),
                                Map.entry("eligibility", "Verified payout account"),
                                Map.entry("application_requirements", "Technical proposal")
                        ),
                        // Duplicate of job-spring-1 to prove deduplication
                        Map.of(
                                "job_id", "job-spring-1-dup",
                                "job_title", "Spring Boot REST API Hardening",
                                "source_url", "https://mock-freelance.test/jobs/spring-1",
                                "client_info", "Verified Enterprise Client",
                                "required_skills", List.of("Java", "Spring Boot"),
                                "budget", "$60/hr",
                                "deliverables", "Implement JWT auth and integration tests",
                                "payment_terms", "Hourly milestone via escrow"
                        )
                );
            }

            @Override
            public Map<String, Object> checkPayoutReadiness(Long userId, Map<String, Object> missionContext) {
                return Map.of(
                        "required", true,
                        "ready", false,
                        "setup_url", "https://mock-freelance.test/settings/payout"
                );
            }

            @Override
            public Map<String, Object> submitApplication(String idempotencyKey, Map<String, Object> payload, Map<String, Object> missionContext) {
                int count = mockSubmitCount.incrementAndGet();
                return Map.of(
                        "ok", true,
                        "submission_id", "sub-" + count,
                        "verified_status", "submitted_and_confirmed",
                        "provider", "MockFreelanceBoard"
                );
            }
        });
    }

    @AfterEach
    void tearDownProviders() {
        orchestrator.unregisterProvider("mock_upwork");
    }

    @Test
    void demonstrationAFreelanceMissionEndToEndWithPayoutBlockerApprovalAndIdempotency() throws Exception {
        // 1. Start freelance mission (with confirmed profile)
        String body = json.writeValueAsString(Map.of(
                "goal", "Find suitable freelance work and prepare applications.",
                "category", "freelance",
                "profile", Map.of("skills", List.of("Java", "Spring Boot"), "hourly_rate", 60)
        ));
        MvcResult startRes = mockMvc.perform(post("/api/v1/missions/start")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.status").value("WAITING_USER"))
                .andExpect(jsonPath("$.mission.blockers[0].blocker_code").value("PAYOUT_ACCOUNT_REQUIRED"))
                .andExpect(jsonPath("$.mission.blockers[0].secure_action_url").value("https://mock-freelance.test/settings/payout"))
                .andReturn();

        JsonNode startJson = json.readTree(startRes.getResponse().getContentAsString());
        String missionId = startJson.at("/mission/mission_id").asText();
        assertEquals(2, startJson.at("/mission/discovered_opportunities").size(), "Duplicate job must be deduplicated");
        System.out.println("[DEMO-A] Started missionId=" + missionId + " status=" + startJson.at("/mission/status").asText()
                + " blocker=" + startJson.at("/mission/blockers/0/blocker_code").asText());

        // Repeated identical start command must NOT create a duplicate mission
        mockMvc.perform(post("/api/v1/missions/start")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate_prevented").value(true))
                .andExpect(jsonPath("$.mission.mission_id").value(missionId));

        // Raw financial secrets must be rejected
        mockMvc.perform(post("/api/v1/missions/" + missionId + "/respond")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"blockerCode\":\"PAYOUT_ACCOUNT_REQUIRED\",\"inputs\":{\"bank_account\":\"1234567890\"},\"confirmedExternalAction\":true}"))
                .andExpect(status().isBadRequest());

        // User completes mock payout setup externally and confirms -> same mission resumes to WAITING_APPROVAL
        MvcResult resumedRes = mockMvc.perform(post("/api/v1/missions/" + missionId + "/respond")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"blockerCode\":\"PAYOUT_ACCOUNT_REQUIRED\",\"confirmedExternalAction\":true,\"maskedAccount\":\"****4821\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.mission_id").value(missionId))
                .andExpect(jsonPath("$.mission.status").value("WAITING_APPROVAL"))
                .andExpect(jsonPath("$.mission.payout_status.masked_account").value("****4821"))
                .andReturn();

        JsonNode resumedJson = json.readTree(resumedRes.getResponse().getContentAsString());
        String approvalId = resumedJson.at("/mission/pending_approval/approval_id").asText();
        String payloadHash = resumedJson.at("/mission/pending_approval/payload_hash").asText();
        System.out.println("[DEMO-A] Resumed missionId=" + missionId + " status=WAITING_APPROVAL approvalId=" + approvalId);

        // Changed payload hash must be rejected
        mockMvc.perform(post("/api/v1/missions/" + missionId + "/approve-submission")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalId\":\"" + approvalId + "\",\"expectedPayloadHash\":\"wronghash\"}"))
                .andExpect(status().isConflict());

        // Worker cannot approve its own mission submission
        mockMvc.perform(post("/api/v1/missions/" + missionId + "/approve-submission")
                        .header("Authorization", "Bearer " + workerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalId\":\"" + approvalId + "\",\"expectedPayloadHash\":\"" + payloadHash + "\"}"))
                .andExpect(status().isForbidden());

        // Exact approval submits once and verifies result
        MvcResult submitRes = mockMvc.perform(post("/api/v1/missions/" + missionId + "/approve-submission")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalId\":\"" + approvalId + "\",\"expectedPayloadHash\":\"" + payloadHash + "\",\"note\":\"Approved\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.status").value("COMPLETED"))
                .andExpect(jsonPath("$.submission.submission_id").value("sub-1"))
                .andReturn();
        System.out.println("[DEMO-A] Approved & submitted once: " + submitRes.getResponse().getContentAsString());

        // Re-submitting must be idempotent and never invoke provider twice
        mockMvc.perform(post("/api/v1/missions/" + missionId + "/approve-submission")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalId\":\"" + approvalId + "\",\"expectedPayloadHash\":\"" + payloadHash + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate_prevented").value(true));
        assertEquals(1, mockSubmitCount.get());
    }

    @Test
    void demonstrationBProjectIntelligenceMissionAndOwnershipIsolation() throws Exception {
        String body = json.writeValueAsString(Map.of(
                "goal", "Find VoiceBridgeProcessService.java and verify its implementation.",
                "category", "project_intelligence",
                "projectId", ownerProject.getId()
        ));
        MvcResult res = mockMvc.perform(post("/api/v1/missions/start")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.status").value("COMPLETED"))
                .andExpect(jsonPath("$.mission.evidence.verified_file").value("VoiceBridgeProcessService.java"))
                .andExpect(jsonPath("$.mission.evidence.source_modified").value(false))
                .andReturn();
        System.out.println("[DEMO-B] Project intelligence mission completed: " + res.getResponse().getContentAsString());

        String missionId = json.readTree(res.getResponse().getContentAsString()).at("/mission/mission_id").asText();

        // Other user cannot read owner's mission
        mockMvc.perform(get("/api/v1/missions/" + missionId)
                        .header("Authorization", "Bearer " + otherJwt))
                .andExpect(status().isNotFound());

        // Capability registry reflects honest capabilities
        mockMvc.perform(get("/api/v1/missions/capabilities")
                        .header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    void demonstrationCPersistentRecoveryAfterMissingInfoAndInterruptionAndPauseCancel() throws Exception {
        // Start freelance mission WITHOUT hourly_rate -> pauses at WAITING_MISSING_INFORMATION
        String body = json.writeValueAsString(Map.of(
                "goal", "Keep searching for suitable paid opportunities.",
                "category", "freelance",
                "profile", Map.of("skills", List.of("Java", "Spring Boot"))
        ));
        MvcResult startRes = mockMvc.perform(post("/api/v1/missions/start")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.status").value("WAITING_MISSING_INFORMATION"))
                .andExpect(jsonPath("$.mission.blockers[0].blocker_code").value("MISSING_PROFILE_INFO"))
                .andReturn();

        String missionId = json.readTree(startRes.getResponse().getContentAsString()).at("/mission/mission_id").asText();
        System.out.println("[DEMO-C] Mission persisted in WAITING_MISSING_INFORMATION missionId=" + missionId);

        // Simulate restart recovery by reading directly from PostgreSQL repository
        AgentTask persisted = taskRepository.findByTaskIdAndUser_Id(missionId, ownerUser.getId()).orElseThrow();
        assertEquals("WAITING_MISSING_INFORMATION", persisted.getStatus());

        // User provides missing hourly_rate -> same mission resumes to WAITING_USER (payout check) without duplicate task
        mockMvc.perform(post("/api/v1/missions/" + missionId + "/respond")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"blockerCode\":\"MISSING_PROFILE_INFO\",\"inputs\":{\"hourly_rate\":65},\"confirmedExternalAction\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.mission_id").value(missionId))
                .andExpect(jsonPath("$.mission.status").value("WAITING_USER"));
        System.out.println("[DEMO-C] Recovered and resumed same missionId=" + missionId + " -> WAITING_USER");

        // Voice command: pause & cancel
        mockMvc.perform(post("/api/v1/missions/voice-command")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"command\":\"pause mission\",\"missionId\":\"" + missionId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.status").value("PAUSED"));

        mockMvc.perform(post("/api/v1/missions/" + missionId + "/cancel")
                        .header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mission.status").value("CANCELLED"));
    }
}
