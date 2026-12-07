package com.aiforge.backend.controller;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.BatchFixContextService;
import com.aiforge.backend.service.BatchFixExecutorService;
import com.aiforge.backend.service.BatchFixPlannerService;
import com.aiforge.backend.service.CodeAgentProgressService;
import com.aiforge.backend.service.CodeAgentService;
import com.aiforge.backend.service.CodeAgentSessionService;
import com.aiforge.backend.service.DependencyGraphService;
import com.aiforge.backend.service.ImportDependencyService;
import com.aiforge.backend.service.ProjectDiagnosticService;
import com.aiforge.backend.service.ProjectService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Authorization regression tests for all 11 project-scoped CodeAgentController endpoints
 * (owner 200, authenticated non-owner 403, unauthenticated 401).
 */
@SpringBootTest
@AutoConfigureMockMvc
class CodeAgentControllerAuthorizationTest {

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
    private DependencyGraphService dependencyGraphService;

    @MockitoBean
    private BatchFixPlannerService batchFixPlannerService;

    @MockitoBean
    private BatchFixContextService batchFixContextService;

    @MockitoBean
    private BatchFixExecutorService batchFixExecutorService;

    @MockitoBean
    private ImportDependencyService importDependencyService;

    @MockitoBean
    private ProjectDiagnosticService projectDiagnosticService;

    @MockitoBean
    private CodeAgentProgressService codeAgentProgressService;

    @MockitoBean
    private CodeAgentSessionService codeAgentSessionService;

    @BeforeEach
    void setUp() {
        User ownerUser = new User(100L, "Owner User", "owner@example.com", "hash", Role.USER);
        User attackerUser = new User(200L, "Attacker User", "attacker@example.com", "hash", Role.USER);
        Project testProject = new Project();

        when(userRepository.findByEmail("owner@example.com")).thenReturn(Optional.of(ownerUser));
        when(userRepository.findByEmail("attacker@example.com")).thenReturn(Optional.of(attackerUser));

        when(projectRepository.findByIdAndUserEmail(PROJECT_ID, "owner@example.com"))
                .thenReturn(Optional.of(testProject));
        when(projectRepository.findByIdAndUserEmail(PROJECT_ID, "attacker@example.com"))
                .thenReturn(Optional.empty());

        when(projectService.resolveProjectPath(PROJECT_ID)).thenReturn(PROJECT_PATH);
        when(codeAgentService.analyzeProject(anyString(), any())).thenReturn("Analysis ok");
        when(codeAgentProgressService.getHistory(PROJECT_ID)).thenReturn(List.of());
    }

    static Stream<Arguments> protectedEndpoints() {
        return Stream.of(
                Arguments.of("POST", "/api/v1/code-agent/analyze",
                        "{\"projectId\":123,\"request\":\"analyze\"}"),
                Arguments.of("POST", "/api/v1/code-agent/dependency-graph",
                        "{\"projectId\":123,\"filePath\":\"src/App.java\",\"depth\":2}"),
                Arguments.of("POST", "/api/v1/code-agent/fix-batch-plan",
                        "{\"projectId\":123,\"errorFile\":\"src/App.java\",\"errorMessage\":\"err\"}"),
                Arguments.of("POST", "/api/v1/code-agent/fix-batch-context",
                        "{\"projectId\":123,\"errorFile\":\"src/App.java\",\"errorMessage\":\"err\"}"),
                Arguments.of("POST", "/api/v1/code-agent/batch-fix-proposal",
                        "{\"projectId\":123,\"errorFile\":\"src/App.java\",\"errorMessage\":\"err\"}"),
                Arguments.of("POST", "/api/v1/code-agent/dependencies",
                        "{\"projectId\":123,\"filePath\":\"src/App.java\"}"),
                Arguments.of("POST", "/api/v1/code-agent/detect-files",
                        "{\"projectId\":123,\"request\":\"fix App.java\"}"),
                Arguments.of("POST", "/api/v1/code-agent/diagnose",
                        "{\"projectId\":123}"),
                Arguments.of("GET", "/api/v1/code-agent/progress/123", null),
                Arguments.of("POST", "/api/v1/code-agent/cancel/123", null),
                Arguments.of("GET", "/api/v1/code-agent/progress/123/history", null)
        );
    }

    private MockHttpServletRequestBuilder buildRequest(String method, String path, String body) {
        MockHttpServletRequestBuilder builder = "GET".equals(method) ? get(path) : post(path);
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return builder;
    }

    private void verifyNoDownstreamSideEffects() {
        verify(projectService, never()).resolveProjectPath(any());
        verify(codeAgentService, never()).analyzeProject(any(), any());
        verify(codeAgentService, never()).detectRelevantFiles(any(), any());
        verify(dependencyGraphService, never()).trace(any(), any(), anyInt());
        verify(batchFixPlannerService, never()).createFixBatch(any(), any(), any());
        verify(batchFixContextService, never()).buildContext(any(), any());
        verify(batchFixExecutorService, never()).createProposal(any());
        verify(importDependencyService, never()).findDependencies(any(), any());
        verify(projectDiagnosticService, never()).diagnose(any());
        verify(codeAgentProgressService, never()).getProgress(any());
        verify(codeAgentProgressService, never()).getHistory(any());
        verify(codeAgentProgressService, never()).update(any(), any(), any(), anyInt());
        verify(codeAgentSessionService, never()).cancel(any());
    }

    @ParameterizedTest(name = "Unauthenticated {0} {1} -> 401")
    @MethodSource("protectedEndpoints")
    void unauthenticatedCaller_rejectedWith401(String method, String path, String body) throws Exception {
        mockMvc.perform(buildRequest(method, path, body))
                .andExpect(status().isUnauthorized());
        verifyNoDownstreamSideEffects();
    }

    @ParameterizedTest(name = "Non-owner {0} {1} -> 403")
    @MethodSource("protectedEndpoints")
    @WithMockUser(username = "attacker@example.com", roles = "USER")
    void nonOwner_rejectedWith403(String method, String path, String body) throws Exception {
        mockMvc.perform(buildRequest(method, path, body))
                .andExpect(status().isForbidden());
        verifyNoDownstreamSideEffects();
    }

    @ParameterizedTest(name = "Owner {0} {1} -> 200")
    @MethodSource("protectedEndpoints")
    @WithMockUser(username = "owner@example.com", roles = "USER")
    void owner_succeedsWith200(String method, String path, String body) throws Exception {
        mockMvc.perform(buildRequest(method, path, body))
                .andExpect(status().isOk());
    }
}
