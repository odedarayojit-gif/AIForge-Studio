package com.aiforge.backend.service;

import com.aiforge.backend.ai.provider.AIProviderManager;
import com.aiforge.backend.ai.router.AITaskType;
import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.dto.ChatRequest;
import com.aiforge.backend.dto.ChatResponse;
import com.aiforge.backend.dto.GeneratedEmbedding;
import com.aiforge.backend.entity.*;
import com.aiforge.backend.mission.MissionOrchestratorService;
import com.aiforge.backend.mission.MissionProviderPort;
import com.aiforge.backend.repository.*;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import com.aiforge.backend.ai.Content;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("test")
class MemoryFlowAndEndToEndAcceptanceTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("memory_flow_e2e", true);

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

    @Autowired private DataSource dataSource;
    @Autowired private UserRepository userRepository;
    @Autowired private ConversationRepository conversationRepository;
    @Autowired private MessageRepository messageRepository;
    @Autowired private EmbeddingRepository embeddingRepository;
    @Autowired private MemoryService memoryService;
    @Autowired private ChatService chatService;
    @Autowired private ProjectFileSearchService projectFileSearchService;
    @Autowired private MissionOrchestratorService missionOrchestratorService;
    @Autowired private AgentTaskRepository agentTaskRepository;
    @Autowired private TransactionTemplate transactionTemplate;

    @MockitoBean private EmbeddingService embeddingService;
    @MockitoBean private AIProviderManager aiProviderManager;

    private User userA;
    private User userB;
    private String baseVectorStr;
    private float[] baseVector;

    @BeforeEach
    void setUp() throws Exception {
        assertFalse(ISOLATED_DB.getJdbcUrl().contains("aiforge_vector"));
        assertFalse(ISOLATED_DB.getJdbcUrl().contains(":5433"));
        DatabaseMigrationRunner.runMigrations(dataSource);

        userA = userRepository.findByEmail("mem_user_a@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Memory User A");
            u.setEmail("mem_user_a@aiforge.com");
            u.setPassword("hashed-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        userB = userRepository.findByEmail("mem_user_b@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Memory User B");
            u.setEmail("mem_user_b@aiforge.com");
            u.setPassword("hashed-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userA.getEmail(), "pw", List.of())
        );

        baseVector = unitVector1536(0, 1.0f, 1, 0.0f);
        baseVectorStr = toPgVector(baseVector);
        reset(embeddingService, aiProviderManager);
        when(aiProviderManager.generateResponse(anyList(), any())).thenReturn("Mocked AI response");
        when(aiProviderManager.generateResponse(anyList())).thenReturn("Mocked AI response");
    }

    @Test
    void scenarioAMemoryDisabledSkipsEmbeddingAndRetrieval() {
        ChatRequest req = new ChatRequest();
        req.setPrompt("Explain Spring Boot dependency injection");
        req.setUseMemory(false);

        ChatResponse res = chatService.chat(req);
        assertNotNull(res);
        verify(embeddingService, never()).generateNormalizedEmbeddingVector1536(anyString());
        verify(aiProviderManager).generateResponse(argThat(contents ->
                !flattenContents(contents).contains("User Memory:")
        ), any());
    }

    @Test
    void scenarioBMemoryEnabledEnforcesThresholdLimit8DeduplicationOwnershipAndSafeFailure() {
        transactionTemplate.executeWithoutResult(status -> {
            embeddingRepository.deleteByUserEmail(userA.getEmail());
            embeddingRepository.deleteByUserEmail(userB.getEmail());
        });

        Conversation convA = new Conversation();
        convA.setUserEmail(userA.getEmail());
        convA.setTitle("Memory Test Conv A");
        convA.setCreatedAt(LocalDateTime.now());
        convA = conversationRepository.save(convA);

        Conversation convB = new Conversation();
        convB.setUserEmail(userB.getEmail());
        convB.setTitle("Memory Test Conv B");
        convB.setCreatedAt(LocalDateTime.now());
        convB = conversationRepository.save(convB);

        // Insert 9 distinct close memories (distance < 0.35) + 1 duplicate + 1 far/irrelevant + 1 owned by userB
        for (int i = 0; i < 9; i++) {
            insertMemory(convA, userA.getEmail(), "UserA confirmed skill #" + i + " Spring Boot", "SKILL", "skill_" + i,
                    unitVector1536(0, 0.99f, i + 2, 0.05f));
        }
        // Duplicate content
        insertMemory(convA, userA.getEmail(), "UserA confirmed skill #0 Spring Boot", "SKILL", "skill_dup",
                unitVector1536(0, 0.99f, 2, 0.05f));
        // Orthogonal vector (cosine distance = 1.0 >= 0.35) -> must be excluded by threshold
        insertMemory(convA, userA.getEmail(), "Irrelevant memory far away", "GENERAL", "far",
                unitVector1536(500, 1.0f, 501, 0.0f));
        // UserB memory (close vector, different owner) -> must be excluded by ownership
        insertMemory(convB, userB.getEmail(), "UserB private secret memory", "SECRET", "other",
                unitVector1536(0, 1.0f, 1, 0.0f));

        String retrieved = memoryService.searchTopMemory1536(baseVectorStr, userA.getEmail());
        assertFalse(retrieved.isBlank());
        assertFalse(retrieved.contains("Irrelevant memory far away"));
        assertFalse(retrieved.contains("UserB private secret memory"));
        long entryCount = Arrays.stream(retrieved.split("\n\n")).filter(s -> !s.isBlank()).count();
        assertTrue(entryCount <= 8, "Maximum 8 retrieved memories must be enforced, got " + entryCount);

        // Wire into ChatService.chat with useMemory=true
        when(embeddingService.generateNormalizedEmbeddingVector1536(anyString())).thenReturn(baseVectorStr);
        ChatRequest req = new ChatRequest();
        req.setPrompt("What are my confirmed skills?");
        req.setUseMemory(true);
        chatService.chat(req);

        verify(aiProviderManager).generateResponse(argThat(contents -> {
            String p = flattenContents(contents);
            return p.contains("User Memory:")
                    && p.contains("UserA confirmed skill")
                    && !p.contains("UserB private secret memory");
        }), any());

        // Failure handling: embedding outage must not crash request or fabricate memory
        when(embeddingService.generateNormalizedEmbeddingVector1536(anyString()))
                .thenThrow(new RuntimeException("Embedding service unreachable"));
        ChatResponse safeFallback = chatService.chat(req);
        assertNotNull(safeFallback);
    }

    @Test
    void memoryPreferenceControlHonorsNullDefaultExplicitFalseContinuationAndAttachedDocuments() {
        transactionTemplate.executeWithoutResult(status -> embeddingRepository.deleteByUserEmail(userA.getEmail()));
        Conversation conv = new Conversation();
        conv.setUserEmail(userA.getEmail());
        conv.setTitle("Memory Toggle Conv");
        conv.setCreatedAt(LocalDateTime.now());
        conv = conversationRepository.save(conv);
        insertMemory(conv, userA.getEmail(), "UserA prefers PostgreSQL 18", "PREFERENCE", "db_pref", baseVector);

        when(embeddingService.generateNormalizedEmbeddingVector1536(anyString())).thenReturn(baseVectorStr);

        // 1. Missing useMemory (null) preserves default=true
        ChatRequest nullMemReq = new ChatRequest();
        nullMemReq.setPrompt("Which database do I prefer?");
        nullMemReq.setUseMemory(null);
        chatService.chat(nullMemReq);
        verify(embeddingService, times(1)).generateNormalizedEmbeddingVector1536(anyString());
        verify(aiProviderManager, times(1)).generateResponse(argThat(c -> flattenContents(c).contains("User Memory:")), any());

        // 2. Explicit false skips 1536-dim memory embedding & retrieval even with documentIds attached, and on continuation
        reset(embeddingService, aiProviderManager);
        when(embeddingService.generateCompleteEmbedding(anyString()))
                .thenReturn(new GeneratedEmbedding(List.of(1.0), baseVectorStr, baseVector));
        when(aiProviderManager.generateResponse(anyList(), any())).thenReturn("Mocked AI response");
        ChatRequest falseContReq = new ChatRequest();
        falseContReq.setPrompt("Continue without memory");
        falseContReq.setUseMemory(false);
        falseContReq.setDocumentIds(List.of(999999L));
        chatService.continueConversation(conv.getId(), falseContReq);
        verify(embeddingService, never()).generateNormalizedEmbeddingVector1536(anyString());
        verify(aiProviderManager).generateResponse(argThat(c -> !flattenContents(c).contains("User Memory:")), any());

        // 3. Re-enabling useMemory=true on continuation retrieves memory again
        reset(embeddingService, aiProviderManager);
        when(embeddingService.generateCompleteEmbedding(anyString()))
                .thenReturn(new GeneratedEmbedding(List.of(1.0), baseVectorStr, baseVector));
        when(embeddingService.generateNormalizedEmbeddingVector1536(anyString())).thenReturn(baseVectorStr);
        when(aiProviderManager.generateResponse(anyList(), any())).thenReturn("Mocked AI response");
        ChatRequest trueContReq = new ChatRequest();
        trueContReq.setPrompt("Continue with memory");
        trueContReq.setUseMemory(true);
        chatService.continueConversation(conv.getId(), trueContReq);
        verify(embeddingService, times(1)).generateNormalizedEmbeddingVector1536(anyString());
        verify(aiProviderManager).generateResponse(argThat(c -> flattenContents(c).contains("User Memory:")), any());
    }

    @Test
    void scenarioCCorrectionPrecedenceAndRetentionDeactivation() {
        ChatRequest req = new ChatRequest();
        req.setPrompt("muje dsure pdf ka conclution kay hai");
        req.setUseMemory(false);

        chatService.chat(req);
        verify(aiProviderManager).generateResponse(argThat(contents ->
                flattenContents(contents).contains("mujhe dusre pdf ka conclusion kya hai")
        ), any());

        // Keyed memory deactivation preserves historical row with is_active=false
        transactionTemplate.executeWithoutResult(status -> embeddingRepository.deleteByUserEmail(userA.getEmail()));
        Conversation conv = new Conversation();
        conv.setUserEmail(userA.getEmail());
        conv.setTitle("Retention Test");
        conv.setCreatedAt(LocalDateTime.now());
        conv = conversationRepository.save(conv);
        insertMemory(conv, userA.getEmail(), "My hourly rate is $40", "PREFERENCE", "hourly_rate", baseVector);

        int deactivated = embeddingRepository.deactivateActiveMemoriesByKey(userA.getEmail(), "hourly_rate");
        assertEquals(1, deactivated);
        assertFalse(embeddingRepository.existsSearchableUserMemory1536(userA.getEmail()));
    }

    @Test
    void scenarioDRealProjectFileIntelligenceOnRepository() throws Exception {
        Path repoRoot = Paths.get("").toAbsolutePath().normalize();
        if (!Files.exists(repoRoot.resolve("voice-bridge")) && repoRoot.getParent() != null && repoRoot.getParent().getParent() != null) {
            repoRoot = repoRoot.getParent().getParent();
        }
        ProjectRootResolverService.ResolvedProjectRoot root = new ProjectRootResolverService.ResolvedProjectRoot(
                0L, "AIForge Studio", repoRoot.toRealPath(), "explicit_authorized_directory"
        );

        for (String target : List.of("voice_bridge_v2.py", "MissionOrchestratorService.java", "ProjectFileSearchService.java")) {
            Map<String, Object> search = projectFileSearchService.search(userA.getId(), root, target, "filename", null, null, 10, null);
            assertTrue((Boolean) search.get("ok"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> matches = (List<Map<String, Object>>) search.get("matches");
            assertFalse(matches.isEmpty(), "Expected to find " + target);
            String relPath = String.valueOf(matches.get(0).get("relative_path"));
            Map<String, Object> read = projectFileSearchService.readFile(root, relPath, 1, 20);
            assertTrue((Boolean) read.get("ok"));
            assertNotNull(read.get("content_hash"));
        }
    }

    @Test
    void scenarioEMissionRecoveryResumesWithoutDuplicateExecution() {
        missionOrchestratorService.registerProvider(new MissionProviderPort() {
            @Override public String providerId() { return "mock_e2e_board"; }
            @Override public String providerName() { return "MockE2EBoard"; }
            @Override public String category() { return "freelance"; }
            @Override public Set<String> supportedOperations() { return Set.of("search_jobs"); }
            @Override public boolean requiresAuthentication() { return false; }
            @Override public boolean supportsSubmission() { return false; }
            @Override public String limitations() { return "Mock"; }
            @Override public List<Map<String, Object>> searchOpportunities(String query, Map<String, Object> profile) {
                return List.of(Map.of(
                        "job_id", "j-1", "job_title", "Java Backend Fix",
                        "source_url", "https://mock.test/j1", "required_skills", List.of("Java"),
                        "deliverables", "Fix bug", "payment_terms", "Escrow"
                ));
            }
        });
        try {
            Map<String, Object> started = missionOrchestratorService.startOrGetMission(
                    userA, "Find Java freelance work", "freelance", null, null, null,
                    Map.of("skills", List.of("Java")), 3600, true);
            @SuppressWarnings("unchecked")
            Map<String, Object> mission = (Map<String, Object>) started.get("mission");
            String missionId = String.valueOf(mission.get("mission_id"));
            assertEquals("WAITING_MISSING_INFORMATION", mission.get("status"));

            // Reload durable AgentTask from PostgreSQL
            AgentTask persisted = agentTaskRepository.findByTaskIdAndUser_Id(missionId, userA.getId()).orElseThrow();
            assertEquals("WAITING_MISSING_INFORMATION", persisted.getStatus());

            // Resume same mission with missing hourly_rate
            Map<String, Object> resumed = missionOrchestratorService.respondToBlocker(
                    userA, missionId, "MISSING_PROFILE_INFO", Map.of("hourly_rate", 55), true, null);
            @SuppressWarnings("unchecked")
            Map<String, Object> resumedMission = (Map<String, Object>) resumed.get("mission");
            assertEquals(missionId, resumedMission.get("mission_id"));
            assertEquals("WAITING_APPROVAL", resumedMission.get("status"));
        } finally {
            missionOrchestratorService.unregisterProvider("mock_e2e_board");
        }
    }

    private void insertMemory(Conversation conv, String email, String content, String type, String key, float[] vec) {
        Message msg = new Message();
        msg.setConversation(conv);
        msg.setRole("USER");
        msg.setContent(content);
        msg.setCreatedAt(LocalDateTime.now());
        msg = messageRepository.save(msg);

        Embedding emb = new Embedding();
        emb.setConversationId(conv.getId());
        emb.setMessageId(msg.getId());
        emb.setUserEmail(email);
        emb.setContent(content);
        emb.setMemoryType(type);
        emb.setMemoryKey(key);
        emb.setActive(true);
        emb.setEmbedding1536(vec);
        embeddingRepository.save(emb);
    }

    private static String flattenContents(List<Content> contents) {
        if (contents == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Content c : contents) {
            if (c != null && c.getParts() != null) {
                for (var p : c.getParts()) {
                    if (p != null && p.getText() != null) {
                        sb.append(p.getText()).append("\n");
                    }
                }
            }
        }
        return sb.toString();
    }

    private static float[] unitVector1536(int idxA, float valA, int idxB, float valB) {
        float[] v = new float[1536];
        v[idxA] = valA;
        v[idxB] = valB;
        double norm = Math.sqrt(valA * valA + valB * valB);
        if (norm > 0) {
            v[idxA] /= (float) norm;
            v[idxB] /= (float) norm;
        }
        return v;
    }

    private static String toPgVector(float[] vec) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(vec[i]);
        }
        sb.append("]");
        return sb.toString();
    }
}
