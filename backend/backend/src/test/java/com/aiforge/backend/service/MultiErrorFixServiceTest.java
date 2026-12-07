package com.aiforge.backend.service;

import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class MultiErrorFixServiceTest {

    private ProjectDiagnosticService projectDiagnosticService;
    private ProjectDiagnosisService projectDiagnosisService;
    private ErrorDependencyService errorDependencyService;
    private CodeAgentService codeAgentService;

    private BatchFixPlannerService batchFixPlannerService;
    private BatchFixContextService batchFixContextService;
    private BatchFixExecutorService batchFixExecutorService;
    private BatchFixApplyService batchFixApplyService;

    private ProjectBuildService projectBuildService;
    private ProjectFileEditService projectFileEditService;
    private CodeAgentProgressService codeAgentProgressService;

    private RuntimeEndpointVerificationService runtimeEndpointVerificationService;
    private RuntimeEndpointDiscoveryService runtimeEndpointDiscoveryService;
    private RuntimeRegressionTestService runtimeRegressionTestService;

    private ProjectInventoryService projectInventoryService;
    private AgentIntentService agentIntentService;

    private MultiErrorFixService service;
    private CodeAgentSessionService codeAgentSessionService;

    private static final String PROJECT_PATH =
            "C:/test-project";

    @BeforeEach
    void setUp() {

        projectDiagnosticService =
                mock(ProjectDiagnosticService.class);

        projectDiagnosisService =
                mock(ProjectDiagnosisService.class);

        errorDependencyService =
                mock(ErrorDependencyService.class);

        codeAgentService =
                mock(CodeAgentService.class);

        batchFixPlannerService =
                mock(BatchFixPlannerService.class);

        batchFixContextService =
                mock(BatchFixContextService.class);

        batchFixExecutorService =
                mock(BatchFixExecutorService.class);

        batchFixApplyService =
                mock(BatchFixApplyService.class);

        projectBuildService =
                mock(ProjectBuildService.class);

        projectFileEditService =
                mock(ProjectFileEditService.class);

        codeAgentProgressService =
                mock(CodeAgentProgressService.class);

        runtimeEndpointVerificationService =
                mock(RuntimeEndpointVerificationService.class);

        runtimeEndpointDiscoveryService =
                mock(RuntimeEndpointDiscoveryService.class);

        runtimeRegressionTestService =
                mock(RuntimeRegressionTestService.class);

        projectInventoryService =
                mock(ProjectInventoryService.class);

        agentIntentService =
                mock(AgentIntentService.class);
        codeAgentSessionService =
                mock(CodeAgentSessionService.class);

        service =
                new MultiErrorFixService(
                        projectDiagnosticService,
                        projectDiagnosisService,
                        errorDependencyService,
                        codeAgentService,
                        batchFixPlannerService,
                        batchFixContextService,
                        batchFixExecutorService,
                        batchFixApplyService,
                        projectBuildService,
                        projectFileEditService,
                        codeAgentProgressService,
                        runtimeEndpointVerificationService,
                        runtimeEndpointDiscoveryService,
                        runtimeRegressionTestService,
                        projectInventoryService,
                        agentIntentService,
                        codeAgentSessionService
                );
    }


    @Test
    void shouldStopWhenAutonomousProjectDiagnosisFails() {

        ProjectInventoryService.ProjectInventory inventory =
                mockProjectInventory();

        when(
                projectInventoryService.analyzeProject(
                        PROJECT_PATH
                )
        ).thenReturn(inventory);

        AgentIntentService.AgentIntentResult intentResult =
                new AgentIntentService.AgentIntentResult(
                        AgentIntentService.AgentIntent.ERROR_FIX,
                        true,
                        AgentIntentService.Scope.WHOLE_PROJECT,
                        false
                );

        when(
                agentIntentService.understand(
                        "fix project logic"
                )
        ).thenReturn(intentResult);

        ProjectDiagnosticService.DiagnosticResult diagnostic =
                mock(
                        ProjectDiagnosticService.DiagnosticResult.class
                );

        when(
                diagnostic.isBuildSuccessful()
        ).thenReturn(true);

        when(
                projectDiagnosticService.diagnose(
                        PROJECT_PATH
                )
        ).thenReturn(diagnostic);

        ProjectBuildService.BuildResult testResult =
                mock(
                        ProjectBuildService.BuildResult.class
                );

        when(
                testResult.isSuccess()
        ).thenReturn(true);

        when(
                testResult.getOutput()
        ).thenReturn("BUILD AND TESTS PASSED");

        when(
                projectBuildService.testProject(
                        PROJECT_PATH
                )
        ).thenReturn(testResult);

        ProjectDiagnosisService.ProjectDiagnosisResult diagnosisResult =
                mock(
                        ProjectDiagnosisService.ProjectDiagnosisResult.class
                );

        when(
                diagnosisResult.isSuccess()
        ).thenReturn(false);

        when(
                projectDiagnosisService.diagnose(
                        PROJECT_PATH
                )
        ).thenReturn(diagnosisResult);

        MultiErrorFixService.MultiFixResult result =
                service.fixProject(
                        1L,
                        PROJECT_PATH,
                        "fix project logic"
                );

        assertNotNull(result);

        assertFalse(result.isSuccess());

        assertEquals(
                1,
                result.getRounds()
        );

        assertEquals(
                1,
                result.getRemainingErrors()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "Project diagnosis could not be completed safely"
                        )
        );

        verify(
                batchFixExecutorService,
                never()
        ).createProposal(
                any(BatchFixContextService.BatchContext.class),
                anyString()
        );

        verify(
                batchFixApplyService,
                never()
        ).applyProposal(
                anyString(),
                any(BatchFixExecutorService.BatchFixProposal.class)
        );
    }


    @Test
    void shouldCompleteWhenNoVerifiedIssueExists() {

        ProjectInventoryService.ProjectInventory inventory =
                mockProjectInventory();

        when(
                projectInventoryService.analyzeProject(
                        PROJECT_PATH
                )
        ).thenReturn(inventory);

        AgentIntentService.AgentIntentResult intentResult =
                new AgentIntentService.AgentIntentResult(
                        AgentIntentService.AgentIntent.ERROR_FIX,
                        true,
                        AgentIntentService.Scope.WHOLE_PROJECT,
                        false
                );

        when(
                agentIntentService.understand(
                        "fix project logic"
                )
        ).thenReturn(intentResult);

        ProjectDiagnosticService.DiagnosticResult diagnostic =
                mock(
                        ProjectDiagnosticService.DiagnosticResult.class
                );

        when(
                diagnostic.isBuildSuccessful()
        ).thenReturn(true);

        when(
                projectDiagnosticService.diagnose(
                        PROJECT_PATH
                )
        ).thenReturn(diagnostic);

        ProjectBuildService.BuildResult testResult =
                mock(
                        ProjectBuildService.BuildResult.class
                );

        when(
                testResult.isSuccess()
        ).thenReturn(true);

        when(
                projectBuildService.testProject(
                        PROJECT_PATH
                )
        ).thenReturn(testResult);

        ProjectDiagnosisService.ProjectDiagnosisResult diagnosisResult =
                mock(
                        ProjectDiagnosisService.ProjectDiagnosisResult.class
                );

        when(
                diagnosisResult.isSuccess()
        ).thenReturn(true);

        when(
                diagnosisResult.getOutput()
        ).thenReturn(
                "PROJECT_STATUS=HEALTHY"
        );

        when(
                projectDiagnosisService.diagnose(
                        PROJECT_PATH
                )
        ).thenReturn(diagnosisResult);

        MultiErrorFixService.MultiFixResult result =
                service.fixProject(
                        1L,
                        PROJECT_PATH,
                        "fix project logic"
                );

        assertNotNull(result);

        assertTrue(result.isSuccess());

        assertEquals(
                1,
                result.getRounds()
        );

        assertEquals(
                0,
                result.getRemainingErrors()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "no additional verified logic issues were found"
                        )
        );

        verify(
                batchFixPlannerService,
                never()
        ).createFixBatch(
                anyString(),
                anyString(),
                anyString()
        );

        verify(
                batchFixExecutorService,
                never()
        ).createProposal(
                any(BatchFixContextService.BatchContext.class),
                anyString()
        );

        verify(
                batchFixApplyService,
                never()
        ).applyProposal(
                anyString(),
                any(BatchFixExecutorService.BatchFixProposal.class)
        );
    }

    @Test
    void shouldVerifyDirectEditWithoutEnteringAutonomousFixLoop() {

        ProjectInventoryService.ProjectInventory inventory =
                mockProjectInventory();

        when(
                projectInventoryService.analyzeProject(
                        PROJECT_PATH
                )
        ).thenReturn(inventory);

        AgentIntentService.AgentIntentResult intentResult =
                new AgentIntentService.AgentIntentResult(
                        AgentIntentService.AgentIntent.ERROR_FIX,
                        false,
                        AgentIntentService.Scope.SELECTED_FILE,
                        false
                );

        when(
                agentIntentService.understand(
                        "rename parameter in ProductController and GET /products/{id} runtime verify"
                )
        ).thenReturn(intentResult);

        /*
         * Runtime endpoint discovered from the changed controller file.
         */
        RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint =
                mock(
                        RuntimeEndpointDiscoveryService.EndpointDescriptor.class
                );

        when(
                endpoint.getHttpMethod()
        ).thenReturn("GET");

        when(
                endpoint.getPath()
        ).thenReturn("/products/{id}");

        when(
                endpoint.getSourceFile()
        ).thenReturn(
                "src/main/java/com/example/ProductController.java"
        );

        when(
                endpoint.getPathVariables()
        ).thenReturn(
                List.of("id")
        );

        when(
                endpoint.getRequestParameters()
        ).thenReturn(
                List.of()
        );

        /*
         * The endpoint is discovered twice:
         *
         * 1. runtime request resolution
         * 2. actual runtime verification dispatch
         *
         * Returning the same endpoint is enough.
         */
        when(
                runtimeEndpointDiscoveryService.discoverEndpoints(
                        PROJECT_PATH
                )
        ).thenReturn(
                List.of(endpoint)
        );

        when(
                runtimeEndpointDiscoveryService.resolveEndpoint(
                        eq(PROJECT_PATH),
                        eq("GET"),
                        eq("/products/{id}")
                )
        ).thenReturn(endpoint);

        /*
         * Runtime verification result.
         */
        RuntimeEndpointVerificationService.VerificationResult runtimeResult =
                mock(
                        RuntimeEndpointVerificationService.VerificationResult.class
                );

        RuntimeRegressionCase regressionCase =
                mock(
                        RuntimeRegressionCase.class
                );

        when(
                runtimeResult.isSuccess()
        ).thenReturn(true);

        when(
                runtimeResult.getOutput()
        ).thenReturn(
                "GET /products/{id} -> 200 OK, 4 fields verified"
        );

        when(
                runtimeResult.getRegressionCase()
        ).thenReturn(
                regressionCase
        );

        when(
                runtimeEndpointVerificationService.verifyRelatedGetEndpoint(
                        eq(PROJECT_PATH),
                        isNull(),
                        eq("/products/{id}")
                )
        ).thenReturn(
                runtimeResult
        );

        /*
         * Generated runtime regression test must pass.
         */
        RuntimeRegressionTestService.RegressionTestResult regressionResult =
                mock(
                        RuntimeRegressionTestService.RegressionTestResult.class
                );

        when(
                regressionResult.isSuccess()
        ).thenReturn(true);

        when(
                regressionResult.getOutput()
        ).thenReturn(
                "RUNTIME REGRESSION TEST PASSED"
        );

        when(
                runtimeRegressionTestService.runRegressionCase(
                        eq(PROJECT_PATH),
                        eq(regressionCase)
                )
        ).thenReturn(
                regressionResult
        );

        /*
         * Final project tests must also pass.
         */
        ProjectBuildService.BuildResult projectTestResult =
                mock(
                        ProjectBuildService.BuildResult.class
                );

        when(
                projectTestResult.isSuccess()
        ).thenReturn(true);

        when(
                projectTestResult.getOutput()
        ).thenReturn(
                "BUILD AND TESTS PASSED"
        );

        when(
                projectBuildService.testProject(
                        PROJECT_PATH
                )
        ).thenReturn(
                projectTestResult
        );

        /*
         * This is the important part:
         *
         * UniversalAgent already performed the direct edit.
         * MultiErrorFixService only receives the changed file
         * list and must verify it.
         */
        List<String> directChangedFiles =
                List.of(
                        "src/main/java/com/example/ProductController.java"
                );

        MultiErrorFixService.MultiFixResult result =
                service.fixProject(
                        1L,
                        PROJECT_PATH,
                        "rename parameter in ProductController and GET /products/{id} runtime verify",
                        false,
                        directChangedFiles
                );

        assertNotNull(result);

        /*
         * Direct edit verification should complete successfully.
         */
        assertTrue(
                result.isSuccess()
        );

        /*
         * IMPORTANT:
         * No autonomous multi-error round should start.
         */
        assertEquals(
                0,
                result.getRounds()
        );

        assertEquals(
                0,
                result.getRemainingErrors()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "Runtime GET endpoint verification"
                        )
        );

        /*
         * Runtime verification MUST happen.
         */
        verify(
                runtimeEndpointVerificationService,
                times(1)
        ).verifyRelatedGetEndpoint(
                eq(PROJECT_PATH),
                isNull(),
                eq("/products/{id}")
        );

        /*
         * Generated runtime regression test MUST happen.
         */
        verify(
                runtimeRegressionTestService,
                times(1)
        ).runRegressionCase(
                eq(PROJECT_PATH),
                eq(regressionCase)
        );

        /*
         * Final project tests MUST happen.
         */
        verify(
                projectBuildService,
                times(1)
        ).testProject(
                PROJECT_PATH
        );

        /*
         * =====================================================
         * SAFETY ASSERTIONS
         * =====================================================
         *
         * Direct edit verification must NEVER enter the
         * autonomous repair pipeline.
         */

        verify(
                batchFixPlannerService,
                never()
        ).createFixBatch(
                anyString(),
                anyString(),
                anyString()
        );

        verify(
                batchFixContextService,
                never()
        ).buildContext(
                anyString(),
                any(
                        BatchFixPlannerService.FixBatch.class
                )
        );

        verify(
                batchFixExecutorService,
                never()
        ).createProposal(
                any(
                        BatchFixContextService.BatchContext.class
                ),
                anyString()
        );

        verify(
                batchFixExecutorService,
                never()
        ).createProposal(
                any(
                        BatchFixContextService.BatchContext.class
                )
        );

        verify(
                batchFixApplyService,
                never()
        ).applyProposal(
                anyString(),
                any(
                        BatchFixExecutorService.BatchFixProposal.class
                )
        );

        /*
         * No normal source/build diagnosis loop should start.
         */
        verify(
                projectDiagnosticService,
                never()
        ).diagnose(
                PROJECT_PATH
        );

        verify(
                projectDiagnosisService,
                never()
        ).diagnose(
                PROJECT_PATH
        );
    }

    @Test
    void shouldPassVerifiedDiagnosisContextToExecutorAndContinueNextRound() {

        ProjectInventoryService.ProjectInventory inventory =
                mockProjectInventory();

        when(
                projectInventoryService.analyzeProject(
                        PROJECT_PATH
                )
        ).thenReturn(inventory);

        AgentIntentService.AgentIntentResult intentResult =
                new AgentIntentService.AgentIntentResult(
                        AgentIntentService.AgentIntent.ERROR_FIX,
                        true,
                        AgentIntentService.Scope.WHOLE_PROJECT,
                        false
                );

        when(
                agentIntentService.understand(
                        "fix project logic"
                )
        ).thenReturn(intentResult);

        ProjectDiagnosticService.DiagnosticResult diagnostic =
                mock(
                        ProjectDiagnosticService.DiagnosticResult.class
                );

        when(
                diagnostic.isBuildSuccessful()
        ).thenReturn(true);

        when(
                projectDiagnosticService.diagnose(
                        PROJECT_PATH
                )
        ).thenReturn(
                diagnostic,
                diagnostic
        );

        ProjectBuildService.BuildResult testResult =
                mock(
                        ProjectBuildService.BuildResult.class
                );

        when(
                testResult.isSuccess()
        ).thenReturn(true);

        when(
                projectBuildService.testProject(
                        PROJECT_PATH
                )
        ).thenReturn(testResult);

        ProjectDiagnosisService.ProjectDiagnosisResult firstDiagnosis =
                mock(
                        ProjectDiagnosisService.ProjectDiagnosisResult.class
                );

        when(
                firstDiagnosis.isSuccess()
        ).thenReturn(true);

        when(
                firstDiagnosis.getOutput()
        ).thenReturn(
                """
                ISSUE_1:
                FILE=src/main/java/TestService.java
                LOCATION=TestService.getName
                PROBLEM=method returns the wrong value
                IMPACT=API returns incorrect business data
                EVIDENCE=source returns "wrong" instead of the expected value
                CONFIDENCE=HIGH
                PROJECT_STATUS=ISSUES_FOUND
                """
        );

        ProjectDiagnosisService.ProjectDiagnosisResult secondDiagnosis =
                mock(
                        ProjectDiagnosisService.ProjectDiagnosisResult.class
                );

        when(
                secondDiagnosis.isSuccess()
        ).thenReturn(true);

        when(
                secondDiagnosis.getOutput()
        ).thenReturn(
                "PROJECT_STATUS=HEALTHY"
        );

        when(
                projectDiagnosisService.diagnose(
                        PROJECT_PATH
                )
        ).thenReturn(
                firstDiagnosis,
                secondDiagnosis
        );

        BatchFixPlannerService.FixBatch fixBatch =
                mock(
                        BatchFixPlannerService.FixBatch.class
                );

        when(
                batchFixPlannerService.createFixBatch(
                        eq(PROJECT_PATH),
                        eq("src/main/java/TestService.java"),
                        anyString()
                )
        ).thenReturn(
                fixBatch
        );

        BatchFixContextService.BatchContext context =
                mock(
                        BatchFixContextService.BatchContext.class
                );

        when(
                batchFixContextService.buildContext(
                        PROJECT_PATH,
                        fixBatch
                )
        ).thenReturn(context);

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public String getName() {
                                return "fixed";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Verified logic fix",
                        List.of(edit)
                );

        when(
                batchFixExecutorService.createProposal(
                        any(BatchFixContextService.BatchContext.class),
                        anyString()
                )
        ).thenReturn(
                proposal
        );

        BatchFixApplyService.BatchApplyResult applyResult =
                mock(
                        BatchFixApplyService.BatchApplyResult.class
                );

        when(
                applyResult.isSuccess()
        ).thenReturn(true);

        when(
                applyResult.isChangesAttempted()
        ).thenReturn(true);

        when(
                applyResult.getMessage()
        ).thenReturn(
                "Verified logic fix applied."
        );

        BatchFixApplyService.AppliedFile appliedFile =
                mock(
                        BatchFixApplyService.AppliedFile.class
                );

        when(
                appliedFile.getFilePath()
        ).thenReturn(
                "src/main/java/TestService.java"
        );

        when(
                applyResult.getFiles()
        ).thenReturn(
                List.of(appliedFile)
        );

        doReturn(
                applyResult
        ).when(
                batchFixApplyService
        ).applyProposal(
                eq(PROJECT_PATH),
                nullable(
                        BatchFixExecutorService.BatchFixProposal.class
                ),
                eq(false)
        );

        MultiErrorFixService.MultiFixResult result =
                service.fixProject(
                        1L,
                        PROJECT_PATH,
                        "fix project logic"
                );

        assertNotNull(result);

        assertTrue(
                result.isSuccess()
        );

        assertEquals(
                2,
                result.getRounds()
        );

        assertEquals(
                0,
                result.getRemainingErrors()
        );

        assertTrue(
                result.getFixedFiles()
                        .contains(
                                "src/main/java/TestService.java"
                        )
        );

        verify(
                batchFixExecutorService,
                times(1)
        ).createProposal(
                eq(context),
                argThat(
                        value ->
                                value.contains(
                                        "VERIFIED PROBLEM"
                                )
                                        && value.contains(
                                        "method returns the wrong value"
                                )
                                        && value.contains(
                                        "source returns"
                                )
                )
        );

        verify(
                batchFixApplyService,
                times(1)
        ).applyProposal(
                eq(PROJECT_PATH),
                eq(proposal),
                eq(false)
        );

        verify(
                projectDiagnosisService,
                times(2)
        ).diagnose(
                PROJECT_PATH
        );
    }


    private ProjectInventoryService.ProjectInventory
    mockProjectInventory() {

        ProjectInventoryService.ProjectInventory inventory =
                mock(
                        ProjectInventoryService.ProjectInventory.class
                );

        when(
                inventory.isSuccess()
        ).thenReturn(true);

        when(
                inventory.getProjectType()
        ).thenReturn("SPRING_BOOT");

        when(
                inventory.getFiles()
        ).thenReturn(
                new ArrayList<>()
        );

        when(
                inventory.getSourceFiles()
        ).thenReturn(
                new ArrayList<>()
        );

        when(
                inventory.getBuildFiles()
        ).thenReturn(
                new ArrayList<>()
        );

        when(
                inventory.getExtensionCounts()
        ).thenReturn(
                Map.of()
        );

        return inventory;
    }

    @Test
    void shouldPerformGuardedContextualRollbackOnRoundFailureAndNeverInvokeGitCheckpoint() {
        User testUser = new User(1L, "Test User", "user@example.com", "hash", Role.USER);
        GitCheckpointService gitCheckpointService = mock(GitCheckpointService.class);
        ReflectionTestUtils.setField(service, "gitCheckpointService", gitCheckpointService);

        ProjectInventoryService.ProjectInventory inventory = mockProjectInventory();
        when(projectInventoryService.analyzeProject(PROJECT_PATH)).thenReturn(inventory);

        AgentIntentService.AgentIntentResult intentResult = new AgentIntentService.AgentIntentResult(
                AgentIntentService.AgentIntent.ERROR_FIX, false, AgentIntentService.Scope.WHOLE_PROJECT, false);
        when(agentIntentService.understand("fix round failure")).thenReturn(intentResult);

        // Initial diagnostic: compile error
        ProjectDiagnosticService.DiagnosticResult initialDiagnostic = mock(ProjectDiagnosticService.DiagnosticResult.class);
        when(initialDiagnostic.isBuildSuccessful()).thenReturn(false);
        when(initialDiagnostic.getTotalErrors()).thenReturn(1);
        BuildErrorParserService.BuildError buildError =
                new BuildErrorParserService.BuildError("src/main/java/TestService.java", 10, 5, "syntax error", "COMPILATION_ERROR");
        when(initialDiagnostic.getErrorsByFile()).thenReturn(Map.of("src/main/java/TestService.java", List.of(buildError)));

        // Post-validation diagnostic: build failed with no safe source errors, triggering rollback
        ProjectDiagnosticService.DiagnosticResult postValidationDiagnostic = mock(ProjectDiagnosticService.DiagnosticResult.class);
        when(postValidationDiagnostic.isBuildSuccessful()).thenReturn(false);
        when(postValidationDiagnostic.getErrorsByFile()).thenReturn(Map.of());
        when(postValidationDiagnostic.getTotalErrors()).thenReturn(0);

        when(projectDiagnosticService.diagnose(PROJECT_PATH))
                .thenReturn(initialDiagnostic)
                .thenReturn(postValidationDiagnostic);

        when(errorDependencyService.findRelatedFiles(eq(PROJECT_PATH), eq("src/main/java/TestService.java")))
                .thenReturn(List.of("src/main/java/TestService.java"));

        BatchFixPlannerService.FixBatch fixBatch = mock(BatchFixPlannerService.FixBatch.class);
        when(batchFixPlannerService.createFixBatch(eq(PROJECT_PATH), eq("src/main/java/TestService.java"), anyString()))
                .thenReturn(fixBatch);

        BatchFixContextService.BatchContext context = mock(BatchFixContextService.BatchContext.class);
        when(batchFixContextService.buildContext(PROJECT_PATH, fixBatch)).thenReturn(context);

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal("src/main/java/TestService.java", "public class TestService {}");
        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal("Syntax fix", List.of(edit));
        when(batchFixExecutorService.createProposal(any(BatchFixContextService.BatchContext.class)))
                .thenReturn(proposal);

        String appliedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        BatchFixApplyService.AppliedFile appliedFile =
                new BatchFixApplyService.AppliedFile("src/main/java/TestService.java", "backup-123.bak", appliedHash);

        BatchFixApplyService.BatchApplyResult applyResult = mock(BatchFixApplyService.BatchApplyResult.class);
        when(applyResult.isSuccess()).thenReturn(true);
        when(applyResult.isChangesAttempted()).thenReturn(true);
        when(applyResult.getMessage()).thenReturn("Syntax fix applied.");
        when(applyResult.getFiles()).thenReturn(List.of(appliedFile));

        doReturn(applyResult).when(batchFixApplyService).applyProposal(
                eq(testUser),
                eq(10L),
                eq(PROJECT_PATH),
                nullable(BatchFixExecutorService.BatchFixProposal.class),
                eq(false)
        );

        // Session is active during execution
        when(codeAgentSessionService.isActive(10L)).thenReturn(true);

        // Validation build fails
        ProjectBuildService.BuildResult roundBuild = mock(ProjectBuildService.BuildResult.class);
        when(roundBuild.isSuccess()).thenReturn(false);
        when(projectBuildService.buildProject(PROJECT_PATH)).thenReturn(roundBuild);

        MultiErrorFixService.MultiFixResult result = service.fixProject(
                testUser,
                10L,
                PROJECT_PATH,
                "fix round failure"
        );

        assertNotNull(result);
        assertFalse(result.isSuccess());

        // Verify contextual guarded restoreBackup was invoked with exact appliedContentHash
        verify(projectFileEditService, times(1)).restoreBackup(
                eq(testUser),
                eq(10L),
                eq(PROJECT_PATH),
                eq("src/main/java/TestService.java"),
                eq("backup-123.bak"),
                eq(appliedHash)
        );

        // Verify GitCheckpointService.restoreFileToCheckpoint was NEVER invoked
        verify(gitCheckpointService, never()).restoreFileToCheckpoint(anyString(), any(), anyString());
    }

    @Test
    void shouldNeverCallGitCheckpointWhenRestoreBackupThrowsException() {
        User testUser = new User(1L, "Test User", "user@example.com", "hash", Role.USER);
        GitCheckpointService gitCheckpointService = mock(GitCheckpointService.class);
        ReflectionTestUtils.setField(service, "gitCheckpointService", gitCheckpointService);

        ProjectInventoryService.ProjectInventory inventory = mockProjectInventory();
        when(projectInventoryService.analyzeProject(PROJECT_PATH)).thenReturn(inventory);

        AgentIntentService.AgentIntentResult intentResult = new AgentIntentService.AgentIntentResult(
                AgentIntentService.AgentIntent.ERROR_FIX, false, AgentIntentService.Scope.WHOLE_PROJECT, false);
        when(agentIntentService.understand("fix round failure")).thenReturn(intentResult);

        // Initial diagnostic: compile error
        ProjectDiagnosticService.DiagnosticResult initialDiagnostic = mock(ProjectDiagnosticService.DiagnosticResult.class);
        when(initialDiagnostic.isBuildSuccessful()).thenReturn(false);
        when(initialDiagnostic.getTotalErrors()).thenReturn(1);
        BuildErrorParserService.BuildError buildError =
                new BuildErrorParserService.BuildError("src/main/java/TestService.java", 10, 5, "syntax error", "COMPILATION_ERROR");
        when(initialDiagnostic.getErrorsByFile()).thenReturn(Map.of("src/main/java/TestService.java", List.of(buildError)));

        // Post-validation diagnostic: build failed with no safe source errors, triggering rollback
        ProjectDiagnosticService.DiagnosticResult postValidationDiagnostic = mock(ProjectDiagnosticService.DiagnosticResult.class);
        when(postValidationDiagnostic.isBuildSuccessful()).thenReturn(false);
        when(postValidationDiagnostic.getErrorsByFile()).thenReturn(Map.of());
        when(postValidationDiagnostic.getTotalErrors()).thenReturn(0);

        when(projectDiagnosticService.diagnose(PROJECT_PATH))
                .thenReturn(initialDiagnostic)
                .thenReturn(postValidationDiagnostic);

        when(errorDependencyService.findRelatedFiles(eq(PROJECT_PATH), eq("src/main/java/TestService.java")))
                .thenReturn(List.of("src/main/java/TestService.java"));

        BatchFixPlannerService.FixBatch fixBatch = mock(BatchFixPlannerService.FixBatch.class);
        when(batchFixPlannerService.createFixBatch(eq(PROJECT_PATH), eq("src/main/java/TestService.java"), anyString()))
                .thenReturn(fixBatch);

        BatchFixContextService.BatchContext context = mock(BatchFixContextService.BatchContext.class);
        when(batchFixContextService.buildContext(PROJECT_PATH, fixBatch)).thenReturn(context);

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal("src/main/java/TestService.java", "public class TestService {}");
        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal("Syntax fix", List.of(edit));
        when(batchFixExecutorService.createProposal(any(BatchFixContextService.BatchContext.class)))
                .thenReturn(proposal);

        String appliedHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        BatchFixApplyService.AppliedFile appliedFile =
                new BatchFixApplyService.AppliedFile("src/main/java/TestService.java", "backup-123.bak", appliedHash);

        BatchFixApplyService.BatchApplyResult applyResult = mock(BatchFixApplyService.BatchApplyResult.class);
        when(applyResult.isSuccess()).thenReturn(true);
        when(applyResult.isChangesAttempted()).thenReturn(true);
        when(applyResult.getMessage()).thenReturn("Syntax fix applied.");
        when(applyResult.getFiles()).thenReturn(List.of(appliedFile));

        doReturn(applyResult).when(batchFixApplyService).applyProposal(
                eq(testUser),
                eq(10L),
                eq(PROJECT_PATH),
                nullable(BatchFixExecutorService.BatchFixProposal.class),
                eq(false)
        );

        // Session is active during execution
        when(codeAgentSessionService.isActive(10L)).thenReturn(true);

        // Validation build fails
        ProjectBuildService.BuildResult roundBuild = mock(ProjectBuildService.BuildResult.class);
        when(roundBuild.isSuccess()).thenReturn(false);
        when(projectBuildService.buildProject(PROJECT_PATH)).thenReturn(roundBuild);

        // Make restoreBackup throw an exception (e.g. stale hash conflict)
        doThrow(new IllegalStateException("Stale hash conflict"))
                .when(projectFileEditService).restoreBackup(
                        eq(testUser), eq(10L), eq(PROJECT_PATH), anyString(), anyString(), anyString());

        MultiErrorFixService.MultiFixResult result = service.fixProject(
                testUser,
                10L,
                PROJECT_PATH,
                "fix round failure"
        );

        assertNotNull(result);
        assertFalse(result.isSuccess());

        // Verify restoreBackup was attempted
        verify(projectFileEditService, times(1)).restoreBackup(
                eq(testUser),
                eq(10L),
                eq(PROJECT_PATH),
                eq("src/main/java/TestService.java"),
                eq("backup-123.bak"),
                eq(appliedHash)
        );

        // Verify gitCheckpointService was NEVER invoked even when restoreBackup threw an exception
        verify(gitCheckpointService, never()).restoreFileToCheckpoint(anyString(), any(), anyString());
    }
}