package com.aiforge.backend.controller;

import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.ResourceNotFoundException;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.CodeAgentService;
import com.aiforge.backend.service.ProjectService;
import org.junit.jupiter.api.AfterEach;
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

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Real HTTP-level security integration tests for POST /api/v1/code-agent/rollback.
 *
 * Exercises the actual Spring Security filter chain (SecurityFilterChain)
 * with MockMvc, HTTP request dispatching, Jackson JSON serialization,
 * and security exception handling.
 */
@SpringBootTest
@AutoConfigureMockMvc
class CodeAgentRollbackHttpSecurityTest {

    private static final String ROLLBACK_ENDPOINT = "/api/v1/code-agent/rollback";
    private static final String VALID_HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CodeAgentService codeAgentService;

    @MockitoBean
    private ProjectService projectService;

    @MockitoBean
    private UserRepository userRepository;

    private User ownerUser;
    private User attackerUser;

    @BeforeEach
    void setUp() {
        ownerUser = new User(100L, "Owner User", "owner@example.com", "hash", Role.USER);
        attackerUser = new User(200L, "Attacker User", "attacker@example.com", "hash", Role.USER);
    }

    @AfterEach
    void verifyLegacyRollbackNeverCalled() {
        // Enforce case 5 across all tests: legacy hashless overload must never be invoked
        verify(codeAgentService, never()).rollbackEdit(anyString(), anyString(), anyString());
    }

    // =========================================================================
    // CASE 1: Unauthenticated HTTP request is rejected by Spring Security filter chain
    // =========================================================================

    @Test
    @DisplayName("Case 1: Unauthenticated HTTP request is rejected with 401 Unauthorized by Spring Security")
    void unauthenticatedRequestRejectedWith401() throws Exception {
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        // Verify request never reached service layer
        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
        verify(projectService, never()).resolveProjectPath(anyLong());
    }

    // =========================================================================
    // CASE 2: Authenticated owner with valid hash reaches contextual guarded service
    // =========================================================================

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 2: Authenticated owner with valid expectedCurrentHash succeeds with 200 OK")
    void authenticatedOwnerWithValidHashReachesGuardedRollbackService() throws Exception {
        when(userRepository.findByEmail("owner@example.com")).thenReturn(Optional.of(ownerUser));
        when(projectService.resolveProjectPath(123L)).thenReturn("/authoritative/project/root");
        when(codeAgentService.rollbackEdit(
                eq(ownerUser),
                eq(123L),
                eq("/authoritative/project/root"),
                eq("src/App.java"),
                eq("backup123.bak"),
                eq(VALID_HASH)
        )).thenReturn("Rollback successful");

        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isOk())
                .andExpect(content().string("Rollback successful"));

        // Verify contextual guarded rollback was invoked with exact verified parameters
        verify(codeAgentService, times(1)).rollbackEdit(
                eq(ownerUser),
                eq(123L),
                eq("/authoritative/project/root"),
                eq("src/App.java"),
                eq("backup123.bak"),
                eq(VALID_HASH)
        );
    }

    // =========================================================================
    // CASE 3: Authenticated non-owner cannot roll back another user's project
    // =========================================================================

    @Test
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    @DisplayName("Case 3: Authenticated non-owner is rejected with 404 NOT_FOUND and no rollback occurs")
    void authenticatedNonOwnerCannotRollbackAnotherUsersProject() throws Exception {
        when(userRepository.findByEmail("attacker@example.com")).thenReturn(Optional.of(attackerUser));
        when(projectService.resolveProjectPath(123L))
                .thenThrow(new ResourceNotFoundException("Project not found"));

        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        // Verify rollback service was never invoked
        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
    }

    // =========================================================================
    // CASE 4: Missing or malformed expectedCurrentHash is rejected before filesystem mutation
    // =========================================================================

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4A: Missing expectedCurrentHash is rejected with 400 BAD_REQUEST before resolution")
    void missingExpectedHashRejectedWith400() throws Exception {
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak"
                }
                """;

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
        verify(projectService, never()).resolveProjectPath(anyLong());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4B: Blank expectedCurrentHash is rejected with 400 BAD_REQUEST")
    void blankExpectedHashRejectedWith400() throws Exception {
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "   "
                }
                """;

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
        verify(projectService, never()).resolveProjectPath(anyLong());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4C: Malformed expectedCurrentHash (uppercase hex) is rejected with 400 BAD_REQUEST")
    void uppercaseMalformedExpectedHashRejectedWith400() throws Exception {
        String uppercaseHash = "0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef";
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(uppercaseHash);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
        verify(projectService, never()).resolveProjectPath(anyLong());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4D: Malformed expectedCurrentHash (invalid length) is rejected with 400 BAD_REQUEST")
    void invalidLengthExpectedHashRejectedWith400() throws Exception {
        String shortHash = "0123456789abcdef";
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(shortHash);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
        verify(projectService, never()).resolveProjectPath(anyLong());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4E: Missing projectId is rejected with 400 BAD_REQUEST")
    void missingProjectIdRejectedWith400() throws Exception {
        String requestJson = """
                {
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4F: Blank relativeFilePath is rejected with 400 BAD_REQUEST")
    void blankRelativeFilePathRejectedWith400() throws Exception {
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
    }

    @Test
    @WithMockUser(username = "owner@example.com", roles = "USER")
    @DisplayName("Case 4G: Blank backupId is rejected with 400 BAD_REQUEST")
    void blankBackupIdRejectedWith400() throws Exception {
        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isBadRequest());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
    }

    // =========================================================================
    // CASE: Authenticated user not found in database returns 401
    // =========================================================================

    @Test
    @WithMockUser(username = "ghost@example.com", roles = "USER")
    @DisplayName("Authenticated principal absent from UserRepository is rejected with 401 UNAUTHORIZED")
    void authenticatedPrincipalNotInDatabaseRejectedWith401() throws Exception {
        when(userRepository.findByEmail("ghost@example.com")).thenReturn(Optional.empty());

        String requestJson = """
                {
                    "projectId": 123,
                    "relativeFilePath": "src/App.java",
                    "backupId": "backup123.bak",
                    "expectedCurrentHash": "%s"
                }
                """.formatted(VALID_HASH);

        mockMvc.perform(
                        post(ROLLBACK_ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(requestJson)
                )
                .andExpect(status().isUnauthorized());

        verify(codeAgentService, never()).rollbackEdit(any(), any(), any(), any(), any(), any());
        verify(projectService, never()).resolveProjectPath(anyLong());
    }
}
