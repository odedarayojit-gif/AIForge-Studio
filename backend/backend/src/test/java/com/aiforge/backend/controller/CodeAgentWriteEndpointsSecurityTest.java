package com.aiforge.backend.controller;

import com.aiforge.backend.dto.ChatResponse;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.BatchFixApplyService;
import com.aiforge.backend.service.ChatService;
import com.aiforge.backend.service.CodeAgentService;
import com.aiforge.backend.service.MultiErrorFixService;
import com.aiforge.backend.service.ProjectFileEditService;
import com.aiforge.backend.service.ProjectService;
import com.aiforge.backend.service.UniversalAgentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Real HTTP-level security integration tests for Stage 5B.4A write endpoints.
 *
 * Verifies that all mutating backend endpoints reject unauthenticated calls (401),
 * reject non-owner calls (403), and invoke contextual guarded services for owners (200).
 */
@SpringBootTest
@AutoConfigureMockMvc
class CodeAgentWriteEndpointsSecurityTest {

    private static final Long PROJECT_ID = 123L;
    private static final String PROJECT_PATH = "/authoritative/project/root";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private ProjectRepository projectRepository;

    @MockitoBean
    private ProjectService projectService;

    @MockitoBean
    private CodeAgentService codeAgentService;

    @MockitoBean
    private BatchFixApplyService batchFixApplyService;

    @MockitoBean
    private MultiErrorFixService multiErrorFixService;

    @MockitoBean
    private UniversalAgentService universalAgentService;

    @MockitoBean
    private ProjectFileEditService projectFileEditService;

    @MockitoBean
    private ChatService chatService;

    private User ownerUser;
    private User attackerUser;
    private Project testProject;

    @BeforeEach
    void setUp() {
        ownerUser = new User(100L, "Owner User", "owner@example.com", "hash", Role.USER);
        attackerUser = new User(200L, "Attacker User", "attacker@example.com", "hash", Role.USER);
        testProject = new Project();

        when(userRepository.findByEmail("owner@example.com")).thenReturn(Optional.of(ownerUser));
        when(userRepository.findByEmail("attacker@example.com")).thenReturn(Optional.of(attackerUser));

        when(projectRepository.findByIdAndUserEmail(PROJECT_ID, "owner@example.com")).thenReturn(Optional.of(testProject));
        when(projectRepository.findByIdAndUserEmail(PROJECT_ID, "attacker@example.com")).thenReturn(Optional.empty());

        when(projectService.resolveProjectPath(PROJECT_ID)).thenReturn(PROJECT_PATH);
    }

    // =========================================================================
    // 1. UniversalAgentController: /api/v1/agent/execute
    // =========================================================================

    @Test
    @DisplayName("UniversalAgent /execute: Unauthenticated request is rejected with 401")
    void universalAgentExecute_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/agent/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userRequest\":\"fix bugs\",\"projectId\":123}")
        ).andExpect(status().isUnauthorized());

        verify(universalAgentService, never()).execute(any());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("UniversalAgent /execute: Non-owner request is rejected with 403")
    void universalAgentExecute_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/agent/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userRequest\":\"fix bugs\",\"projectId\":123}")
        ).andExpect(status().isForbidden());

        verify(universalAgentService, never()).execute(any());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("UniversalAgent /execute: Owner request succeeds with 200 and passes User context")
    void universalAgentExecute_owner_succeedsWith200() throws Exception {
        when(universalAgentService.execute(any(UniversalAgentService.AgentRequest.class)))
                .thenReturn(UniversalAgentService.AgentResult.success("Execution finished", null));

        mockMvc.perform(
                post("/api/v1/agent/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userRequest\":\"fix bugs\",\"projectId\":123}")
        ).andExpect(status().isOk());

        verify(universalAgentService, times(1)).execute(argThat(req ->
                req != null && ownerUser.equals(req.getUser()) && PROJECT_ID.equals(req.getProjectId())
        ));
    }

    // =========================================================================
    // 2. CodeAgentController: /api/v1/code-agent/execute-batch-fix
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /execute-batch-fix: Unauthenticated request is rejected with 401")
    void executeBatchFix_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/execute-batch-fix")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"errorFile\":\"src/App.java\",\"errorMessage\":\"error\"}")
        ).andExpect(status().isUnauthorized());

        verify(batchFixApplyService, never()).applyProposal(any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /execute-batch-fix: Non-owner request is rejected with 403")
    void executeBatchFix_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/execute-batch-fix")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"errorFile\":\"src/App.java\",\"errorMessage\":\"error\"}")
        ).andExpect(status().isForbidden());

        verify(batchFixApplyService, never()).applyProposal(any(), any(), any(), any());
    }

    // =========================================================================
    // 3. CodeAgentController: /api/v1/code-agent/test-backend-rollback
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /test-backend-rollback: Unauthenticated request is rejected with 401")
    void testBackendRollback_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/test-backend-rollback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"filePath\":\"src/App.java\",\"instruction\":\"rollback test\"}")
        ).andExpect(status().isUnauthorized());

        verify(batchFixApplyService, never()).applyProposal(any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /test-backend-rollback: Non-owner request is rejected with 403")
    void testBackendRollback_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/test-backend-rollback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"filePath\":\"src/App.java\",\"instruction\":\"rollback test\"}")
        ).andExpect(status().isForbidden());

        verify(batchFixApplyService, never()).applyProposal(any(), any(), any(), any());
    }

    // =========================================================================
    // 4. CodeAgentController: /api/v1/code-agent/auto-fix
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /auto-fix: Unauthenticated request is rejected with 401")
    void autoFix_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/auto-fix")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"request\":\"fix error\"}")
        ).andExpect(status().isUnauthorized());

        verify(universalAgentService, never()).execute(any());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /auto-fix: Non-owner request is rejected with 403")
    void autoFix_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/auto-fix")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"request\":\"fix error\"}")
        ).andExpect(status().isForbidden());

        verify(universalAgentService, never()).execute(any());
    }

    // =========================================================================
    // 5. CodeAgentController: /api/v1/code-agent/apply-prepared-edit
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /apply-prepared-edit: Unauthenticated request is rejected with 401")
    void applyPreparedEdit_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/apply-prepared-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"preparedEditId\":\"prep-123\",\"expectedCurrentHash\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}")
        ).andExpect(status().isUnauthorized());

        verify(codeAgentService, never()).applyPreparedEdit(any(), any(), any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /apply-prepared-edit: Non-owner request is rejected with 403")
    void applyPreparedEdit_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/apply-prepared-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"preparedEditId\":\"prep-123\",\"expectedCurrentHash\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}")
        ).andExpect(status().isForbidden());

        verify(codeAgentService, never()).applyPreparedEdit(any(), any(), any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /apply-prepared-edit: Authenticated owner reaches guarded service and returns appliedContentHash")
    void applyPreparedEdit_authenticatedOwner_validHash_reachesGuardedService() throws Exception {
        String expectedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String appliedHash = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        CodeAgentService.CodeEditResult expectedResult = new CodeAgentService.CodeEditResult(
                "src/Service.java",
                "Prepared edit applied.",
                "backup-prep.bak",
                true,
                List.of("src/Service.java"),
                appliedHash
        );

        when(codeAgentService.applyPreparedEdit(
                eq(ownerUser),
                eq(PROJECT_ID),
                eq(PROJECT_PATH),
                eq("prep-123"),
                eq("refactor"),
                eq(expectedHash)
        )).thenReturn(expectedResult);

        mockMvc.perform(
                post("/api/v1/code-agent/apply-prepared-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "projectId": 123,
                                    "preparedEditId": "prep-123",
                                    "request": "refactor",
                                    "expectedCurrentHash": "%s"
                                }
                                """.formatted(expectedHash))
        ).andExpect(status().isOk())
         .andExpect(jsonPath("$.success").value(true))
         .andExpect(jsonPath("$.filePath").value("src/Service.java"))
         .andExpect(jsonPath("$.backupId").value("backup-prep.bak"))
         .andExpect(jsonPath("$.appliedContentHash").value(appliedHash));

        verify(codeAgentService).applyPreparedEdit(
                eq(ownerUser),
                eq(PROJECT_ID),
                eq(PROJECT_PATH),
                eq("prep-123"),
                eq("refactor"),
                eq(expectedHash)
        );
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /apply-prepared-edit: Malformed expectedCurrentHash is rejected with 400")
    void applyPreparedEdit_invalidHash_rejectedWith400() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/apply-prepared-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "projectId": 123,
                                    "preparedEditId": "prep-123",
                                    "request": "refactor",
                                    "expectedCurrentHash": "bad-hash"
                                }
                                """)
        ).andExpect(status().isBadRequest());

        verify(codeAgentService, never()).applyPreparedEdit(any(), any(), any(), any(), any(), any());
    }

    // =========================================================================
    // 6. CodeAgentController: /api/v1/code-agent/fix-all-errors
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /fix-all-errors: Unauthenticated request is rejected with 401")
    void fixAllErrors_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/fix-all-errors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"request\":\"fix all\"}")
        ).andExpect(status().isUnauthorized());

        verify(multiErrorFixService, never()).fixProject(any(User.class), anyLong(), anyString(), anyString());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /fix-all-errors: Non-owner request is rejected with 403")
    void fixAllErrors_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/fix-all-errors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"request\":\"fix all\"}")
        ).andExpect(status().isForbidden());

        verify(multiErrorFixService, never()).fixProject(any(User.class), anyLong(), anyString(), anyString());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /fix-all-errors: Authenticated owner reaches MultiErrorFixService with User context and gets 200")
    void fixAllErrors_owner_succeedsWith200() throws Exception {
        MultiErrorFixService.MultiFixResult fixResult = new MultiErrorFixService.MultiFixResult(
                true,
                1,
                0,
                List.of("src/App.java"),
                List.of("Fixed compilation error"),
                "Project errors fixed."
        );
        when(multiErrorFixService.fixProject(ownerUser, PROJECT_ID, PROJECT_PATH, "fix all"))
                .thenReturn(fixResult);
        when(chatService.saveCodeAgentResult(isNull(), eq(PROJECT_ID), eq("owner@example.com"), eq("fix all"), anyString()))
                .thenReturn(new ChatResponse(55L, "fix all", "Project errors fixed.", List.of()));

        mockMvc.perform(
                post("/api/v1/code-agent/fix-all-errors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"request\":\"fix all\"}")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversationId").value(55))
                .andExpect(jsonPath("$.message").value("Project errors fixed."));

        verify(multiErrorFixService, times(1)).fixProject(ownerUser, PROJECT_ID, PROJECT_PATH, "fix all");
    }

    // =========================================================================
    // 7. CodeAgentController: /api/v1/code-agent/apply-guarded-edit
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /apply-guarded-edit: Unauthenticated request is rejected with 401")
    void applyGuardedEdit_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/apply-guarded-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"relativeFilePath\":\"src/App.java\",\"newContent\":\"class App{}\",\"expectedCurrentHash\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}")
        ).andExpect(status().isUnauthorized());

        verify(projectFileEditService, never()).updateFile(any(User.class), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /apply-guarded-edit: Non-owner request is rejected with 403")
    void applyGuardedEdit_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/apply-guarded-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"relativeFilePath\":\"src/App.java\",\"newContent\":\"class App{}\",\"expectedCurrentHash\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}")
        ).andExpect(status().isForbidden());

        verify(projectFileEditService, never()).updateFile(any(User.class), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /apply-guarded-edit: Authenticated owner reaches guarded update service and receives 200 with appliedContentHash")
    void applyGuardedEdit_owner_succeedsWith200AndHash() throws Exception {
        String expectedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String appliedHash = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

        ProjectFileEditService.EditResult editResult = new ProjectFileEditService.EditResult(
                "src/App.java",
                "backup-app.bak",
                appliedHash
        );

        when(projectFileEditService.updateFile(
                eq(ownerUser),
                eq(PROJECT_ID),
                eq(PROJECT_PATH),
                eq("src/App.java"),
                eq("class App{}"),
                eq(expectedHash)
        )).thenReturn(editResult);

        mockMvc.perform(
                post("/api/v1/code-agent/apply-guarded-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "projectId": 123,
                                    "relativeFilePath": "src/App.java",
                                    "newContent": "class App{}",
                                    "expectedCurrentHash": "%s"
                                }
                                """.formatted(expectedHash))
        ).andExpect(status().isOk())
         .andExpect(jsonPath("$.success").value(true))
         .andExpect(jsonPath("$.filePath").value("src/App.java"))
         .andExpect(jsonPath("$.backupId").value("backup-app.bak"))
         .andExpect(jsonPath("$.appliedContentHash").value(appliedHash));

        verify(projectFileEditService).updateFile(
                eq(ownerUser),
                eq(PROJECT_ID),
                eq(PROJECT_PATH),
                eq("src/App.java"),
                eq("class App{}"),
                eq(expectedHash)
        );
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /apply-guarded-edit: Malformed expectedCurrentHash is rejected with 400 before filesystem mutation")
    void applyGuardedEdit_invalidHash_rejectedWith400() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/apply-guarded-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "projectId": 123,
                                    "relativeFilePath": "src/App.java",
                                    "newContent": "class App{}",
                                    "expectedCurrentHash": "not-a-valid-sha256-hex"
                                }
                                """)
        ).andExpect(status().isBadRequest());

        verify(projectFileEditService, never()).updateFile(any(), any(), any(), any(), any(), any());
    }

    // =========================================================================
    // 8. CodeAgentController: /api/v1/code-agent/prepare-edit
    // =========================================================================

    @Test
    @DisplayName("CodeAgent /prepare-edit: Unauthenticated request is rejected with 401")
    void prepareEdit_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/prepare-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"relativeFilePath\":\"src/App.java\",\"request\":\"fix bug\"}")
        ).andExpect(status().isUnauthorized());

        verify(codeAgentService, never()).prepareEdit(any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("CodeAgent /prepare-edit: Non-owner request is rejected with 403")
    void prepareEdit_nonOwner_rejectedWith403() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/prepare-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":123,\"relativeFilePath\":\"src/App.java\",\"request\":\"fix bug\"}")
        ).andExpect(status().isForbidden());

        verify(codeAgentService, never()).prepareEdit(any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /prepare-edit: Malformed expectedCurrentHash is rejected with 400")
    void prepareEdit_invalidHash_rejectedWith400() throws Exception {
        mockMvc.perform(
                post("/api/v1/code-agent/prepare-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "projectId": 123,
                                    "relativeFilePath": "src/App.java",
                                    "request": "fix bug",
                                    "expectedCurrentHash": "bad-hash"
                                }
                                """)
        ).andExpect(status().isBadRequest());

        verify(codeAgentService, never()).prepareEdit(any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("CodeAgent /prepare-edit: Authenticated owner passes valid expectedCurrentHash and reaches service")
    void prepareEdit_authenticatedOwner_validHash_reachesService() throws Exception {
        String expectedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        CodeAgentService.CodeEditPlan expectedPlan = new CodeAgentService.CodeEditPlan(
                "src/App.java",
                "old code",
                "new code",
                "prep-abc",
                expectedHash
        );

        when(codeAgentService.prepareEdit(
                eq(PROJECT_PATH),
                eq("src/App.java"),
                eq("fix bug"),
                eq(expectedHash)
        )).thenReturn(expectedPlan);

        mockMvc.perform(
                post("/api/v1/code-agent/prepare-edit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "projectId": 123,
                                    "relativeFilePath": "src/App.java",
                                    "request": "fix bug",
                                    "expectedCurrentHash": "%s"
                                }
                                """.formatted(expectedHash))
        ).andExpect(status().isOk())
         .andExpect(jsonPath("$.filePath").value("src/App.java"))
         .andExpect(jsonPath("$.preparedEditId").value("prep-abc"))
         .andExpect(jsonPath("$.contentHash").value(expectedHash));

        verify(codeAgentService).prepareEdit(
                eq(PROJECT_PATH),
                eq("src/App.java"),
                eq("fix bug"),
                eq(expectedHash)
        );
    }
}
