package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertFalse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class UniversalAgentServiceTest {

    @Test
    void shouldPassDirectChangedFilesToVerificationFlow() {

        AgentPlannerService agentPlannerService =
                mock(AgentPlannerService.class);

        ProjectService projectService =
                mock(ProjectService.class);

        CodeAgentService codeAgentService =
                mock(CodeAgentService.class);

        MultiErrorFixService multiErrorFixService =
                mock(MultiErrorFixService.class);

        UniversalAgentService service =
                new UniversalAgentService(
                        agentPlannerService,
                        projectService,
                        codeAgentService,
                        multiErrorFixService
                );

        String userRequest =
                "In ProductController.java only, rename the addProduct request body parameter from newProduct to productToSave. Build and runtime verify the change.";

        String projectPath =
                "C:/test-project";

        Long projectId = 1L;

        List<String> directChangedFiles =
                List.of(
                        "src/main/java/com/example/ProductController.java"
                );

        AgentPlannerService.AgentPlanResult plan =
                mock(
                        AgentPlannerService.AgentPlanResult.class
                );

        when(
                plan.isSuccess()
        ).thenReturn(true);

        when(
                plan.getAction()
        ).thenReturn(
                "CODE_AGENT"
        );

        when(
                plan.isConfirmationRequired()
        ).thenReturn(false);

        when(
                plan.getCapabilities()
        ).thenReturn(
                List.of(
                        "CODE_EDIT_SELECTED",
                        "BUILD",
                        "RUNTIME_VERIFY"
                )
        );

        when(
                agentPlannerService.createPlan(
                        userRequest
                )
        ).thenReturn(
                plan
        );

        when(
                projectService.resolveProjectPath(
                        projectId
                )
        ).thenReturn(
                projectPath
        );

        CodeAgentService.CodeEditResult editResult =
                mock(
                        CodeAgentService.CodeEditResult.class
                );

        when(
                editResult.isSuccess()
        ).thenReturn(true);

        when(
                editResult.getMessage()
        ).thenReturn(
                "Direct code edit completed."
        );

        when(
                editResult.getFilePath()
        ).thenReturn(
                "src/main/java/com/example/ProductController.java"
        );

        when(
                editResult.getChangedFiles()
        ).thenReturn(
                directChangedFiles
        );

        when(
                codeAgentService.autoFix(
                        projectPath,
                        userRequest
                )
        ).thenReturn(
                editResult
        );

        MultiErrorFixService.MultiFixResult multiFixResult =
                mock(
                        MultiErrorFixService.MultiFixResult.class
                );

        when(
                multiFixResult.isSuccess()
        ).thenReturn(true);

        when(
                multiFixResult.getMessage()
        ).thenReturn(
                "Runtime GET endpoint verification passed."
        );

        when(
                multiFixResult.getFixedFiles()
        ).thenReturn(
                List.of()
        );

        when(
                multiErrorFixService.fixProject(
                        eq(projectId),
                        eq(projectPath),
                        eq(userRequest),
                        eq(true),
                        eq(directChangedFiles)
                )
        ).thenReturn(
                multiFixResult
        );

        UniversalAgentService.AgentRequest request =
                new UniversalAgentService.AgentRequest(
                        userRequest,
                        projectId,
                        100L
                );

        UniversalAgentService.AgentResult result =
                service.execute(
                        request
                );

        assertNotNull(result);

        assertTrue(
                result.isSuccess()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "Runtime GET endpoint verification passed"
                        )
        );

        verify(
                agentPlannerService,
                times(1)
        ).createPlan(
                userRequest
        );

        verify(
                projectService,
                times(1)
        ).resolveProjectPath(
                projectId
        );

        verify(
                codeAgentService,
                times(1)
        ).autoFix(
                projectPath,
                userRequest
        );

        verify(
                multiErrorFixService,
                times(1)
        ).fixProject(
                eq(projectId),
                eq(projectPath),
                eq(userRequest),
                eq(true),
                eq(directChangedFiles)
        );
    }

    @Test
    void shouldNotUseDirectEditForAutonomousProjectDiagnosis() {

        AgentPlannerService agentPlannerService =
                mock(AgentPlannerService.class);

        ProjectService projectService =
                mock(ProjectService.class);

        CodeAgentService codeAgentService =
                mock(CodeAgentService.class);

        MultiErrorFixService multiErrorFixService =
                mock(MultiErrorFixService.class);

        UniversalAgentService service =
                new UniversalAgentService(
                        agentPlannerService,
                        projectService,
                        codeAgentService,
                        multiErrorFixService
                );

        String userRequest =
                "Find project problems and fix them.";

        String projectPath =
                "C:/test-project";

        Long projectId = 1L;

        AgentPlannerService.AgentPlanResult plan =
                mock(
                        AgentPlannerService.AgentPlanResult.class
                );

        when(
                plan.isSuccess()
        ).thenReturn(true);

        when(
                plan.getAction()
        ).thenReturn(
                "CODE_AGENT"
        );

        when(
                plan.isConfirmationRequired()
        ).thenReturn(false);

        when(
                plan.getCapabilities()
        ).thenReturn(
                List.of(
                        "PROJECT_DIAGNOSIS",
                        "MULTI_ERROR_FIX",
                        "BUILD"
                )
        );

        when(
                agentPlannerService.createPlan(
                        userRequest
                )
        ).thenReturn(
                plan
        );

        when(
                projectService.resolveProjectPath(
                        projectId
                )
        ).thenReturn(
                projectPath
        );

        MultiErrorFixService.MultiFixResult multiFixResult =
                mock(
                        MultiErrorFixService.MultiFixResult.class
                );

        when(
                multiFixResult.isSuccess()
        ).thenReturn(true);

        when(
                multiFixResult.getMessage()
        ).thenReturn(
                "Project successfully fixed."
        );

        when(
                multiFixResult.getFixedFiles()
        ).thenReturn(
                List.of()
        );

        when(
                multiErrorFixService.fixProject(
                        eq(projectId),
                        eq(projectPath),
                        eq(userRequest),
                        eq(false),
                        eq(List.of())
                )
        ).thenReturn(
                multiFixResult
        );

        UniversalAgentService.AgentRequest request =
                new UniversalAgentService.AgentRequest(
                        userRequest,
                        projectId,
                        101L
                );

        UniversalAgentService.AgentResult result =
                service.execute(
                        request
                );

        assertNotNull(result);

        assertTrue(
                result.isSuccess()
        );

        verify(
                codeAgentService,
                never()
        ).autoFix(
                anyString(),
                anyString()
        );

        verify(
                multiErrorFixService,
                times(1)
        ).fixProject(
                eq(projectId),
                eq(projectPath),
                eq(userRequest),
                eq(false),
                eq(List.of())
        );
    }
    @Test
    void confirmationConsumesStoredPlanWithoutCallingPlannerAgain() {

        AgentPlannerService agentPlannerService =
                mock(AgentPlannerService.class);

        ProjectService projectService =
                mock(ProjectService.class);

        CodeAgentService codeAgentService =
                mock(CodeAgentService.class);

        MultiErrorFixService multiErrorFixService =
                mock(MultiErrorFixService.class);

        UniversalAgentService service =
                new UniversalAgentService(
                        agentPlannerService,
                        projectService,
                        codeAgentService,
                        multiErrorFixService
                );

        String originalRequest =
                "Rename the addProduct request body parameter from newProduct to productToSave.";

        Long projectId = 10L;
        Long conversationId = 200L;

        AgentPlannerService.AgentPlanResult plan =
                mock(
                        AgentPlannerService.AgentPlanResult.class
                );

        when(plan.isSuccess())
                .thenReturn(true);

        when(plan.getAction())
                .thenReturn("CODE_AGENT");

        when(plan.isConfirmationRequired())
                .thenReturn(true);

        when(plan.getCapabilities())
                .thenReturn(
                        List.of("CODE_EDIT_SELECTED")
                );

        when(
                agentPlannerService.createPlan(
                        originalRequest
                )
        ).thenReturn(plan);

        CodeAgentService.CodeEditResult editResult =
                mock(
                        CodeAgentService.CodeEditResult.class
                );

        when(editResult.isSuccess())
                .thenReturn(true);

        when(editResult.getMessage())
                .thenReturn("Direct code edit completed.");

        when(editResult.getFilePath())
                .thenReturn(
                        "src/main/java/com/example/ProductController.java"
                );

        when(editResult.getChangedFiles())
                .thenReturn(
                        List.of(
                                "src/main/java/com/example/ProductController.java"
                        )
                );

        when(
                projectService.resolveProjectPath(
                        projectId
                )
        ).thenReturn(
                "C:/test-project"
        );

        when(
                codeAgentService.autoFix(
                        "C:/test-project",
                        originalRequest
                )
        ).thenReturn(editResult);

        UniversalAgentService.AgentResult firstResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                originalRequest,
                                projectId,
                                conversationId
                        )
                );

        assertNotNull(firstResult);

        assertTrue(
                firstResult.isConfirmationRequired()
        );

        UniversalAgentService.AgentResult confirmResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                "ok confirm",
                                999L,
                                conversationId
                        )
                );

        assertNotNull(confirmResult);

        assertTrue(
                confirmResult.isSuccess()
        );

        verify(
                agentPlannerService,
                times(1)
        ).createPlan(
                originalRequest
        );

        verify(
                codeAgentService,
                times(1)
        ).autoFix(
                "C:/test-project",
                originalRequest
        );
    }

    @Test
    void confirmationUsesStoredProjectIdAndOriginalRequest() {

        AgentPlannerService agentPlannerService =
                mock(AgentPlannerService.class);

        ProjectService projectService =
                mock(ProjectService.class);

        CodeAgentService codeAgentService =
                mock(CodeAgentService.class);

        MultiErrorFixService multiErrorFixService =
                mock(MultiErrorFixService.class);

        UniversalAgentService service =
                new UniversalAgentService(
                        agentPlannerService,
                        projectService,
                        codeAgentService,
                        multiErrorFixService
                );

        String originalRequest =
                "Rename ProductController parameter safely.";

        Long originalProjectId = 55L;
        Long confirmationProjectId = 999L;
        Long conversationId = 300L;

        AgentPlannerService.AgentPlanResult plan =
                mock(
                        AgentPlannerService.AgentPlanResult.class
                );

        when(plan.isSuccess())
                .thenReturn(true);

        when(plan.getAction())
                .thenReturn("CODE_AGENT");

        when(plan.isConfirmationRequired())
                .thenReturn(true);

        when(plan.getCapabilities())
                .thenReturn(
                        List.of("CODE_EDIT_SELECTED")
                );

        when(
                agentPlannerService.createPlan(
                        originalRequest
                )
        ).thenReturn(plan);

        when(
                projectService.resolveProjectPath(
                        originalProjectId
                )
        ).thenReturn(
                "C:/original-project"
        );

        CodeAgentService.CodeEditResult editResult =
                mock(
                        CodeAgentService.CodeEditResult.class
                );

        when(editResult.isSuccess())
                .thenReturn(true);

        when(editResult.getMessage())
                .thenReturn("Stored plan executed successfully.");

        when(editResult.getFilePath())
                .thenReturn(
                        "src/main/java/com/example/ProductController.java"
                );

        when(editResult.getChangedFiles())
                .thenReturn(
                        List.of(
                                "src/main/java/com/example/ProductController.java"
                        )
                );

        when(
                codeAgentService.autoFix(
                        "C:/original-project",
                        originalRequest
                )
        ).thenReturn(editResult);

        UniversalAgentService.AgentResult firstResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                originalRequest,
                                originalProjectId,
                                conversationId
                        )
                );

        assertTrue(
                firstResult.isConfirmationRequired()
        );

        UniversalAgentService.AgentResult confirmResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                "confirm",
                                confirmationProjectId,
                                conversationId
                        )
                );

        assertNotNull(confirmResult);

        assertTrue(
                confirmResult.isSuccess()
        );

        verify(
                projectService,
                times(1)
        ).resolveProjectPath(
                originalProjectId
        );

        verify(
                projectService,
                never()
        ).resolveProjectPath(
                confirmationProjectId
        );

        verify(
                codeAgentService,
                times(1)
        ).autoFix(
                "C:/original-project",
                originalRequest
        );

        verify(
                agentPlannerService,
                times(1)
        ).createPlan(
                originalRequest
        );
    }

    @Test
    void failedConfirmationExecutionKeepsPendingPlanForRetry() {

        AgentPlannerService agentPlannerService =
                mock(AgentPlannerService.class);

        ProjectService projectService =
                mock(ProjectService.class);

        CodeAgentService codeAgentService =
                mock(CodeAgentService.class);

        MultiErrorFixService multiErrorFixService =
                mock(MultiErrorFixService.class);

        UniversalAgentService service =
                new UniversalAgentService(
                        agentPlannerService,
                        projectService,
                        codeAgentService,
                        multiErrorFixService
                );

        String originalRequest =
                "Rename ProductController parameter.";

        Long projectId = 70L;
        Long conversationId = 400L;

        AgentPlannerService.AgentPlanResult plan =
                mock(
                        AgentPlannerService.AgentPlanResult.class
                );

        when(plan.isSuccess())
                .thenReturn(true);

        when(plan.getAction())
                .thenReturn("CODE_AGENT");

        when(plan.isConfirmationRequired())
                .thenReturn(true);

        when(plan.getCapabilities())
                .thenReturn(
                        List.of("CODE_EDIT_SELECTED")
                );

        when(
                agentPlannerService.createPlan(
                        originalRequest
                )
        ).thenReturn(plan);

        when(
                projectService.resolveProjectPath(
                        projectId
                )
        ).thenReturn(
                "C:/test-project"
        );

        CodeAgentService.CodeEditResult failedEditResult =
                mock(
                        CodeAgentService.CodeEditResult.class
                );

        when(failedEditResult.isSuccess())
                .thenReturn(false);

        when(failedEditResult.getMessage())
                .thenReturn("Direct code edit failed.");

        when(failedEditResult.getFilePath())
                .thenReturn(
                        "src/main/java/com/example/ProductController.java"
                );

        when(failedEditResult.getChangedFiles())
                .thenReturn(
                        List.of()
                );

        when(
                codeAgentService.autoFix(
                        "C:/test-project",
                        originalRequest
                )
        ).thenReturn(
                failedEditResult
        );

        UniversalAgentService.AgentResult firstResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                originalRequest,
                                projectId,
                                conversationId
                        )
                );

        assertTrue(
                firstResult.isConfirmationRequired()
        );

        UniversalAgentService.AgentResult firstConfirm =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                "confirm",
                                projectId,
                                conversationId
                        )
                );

        assertNotNull(firstConfirm);

        assertFalse(
                firstConfirm.isSuccess()
        );

        UniversalAgentService.AgentResult retryConfirm =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                "confirm",
                                projectId,
                                conversationId
                        )
                );

        assertNotNull(retryConfirm);

        assertFalse(
                retryConfirm.isSuccess()
        );

        verify(
                agentPlannerService,
                times(1)
        ).createPlan(
                originalRequest
        );

        verify(
                codeAgentService,
                times(2)
        ).autoFix(
                "C:/test-project",
                originalRequest
        );
    }
    @Test
    void duplicateConcurrentConfirmationExecutesPlanAtMostOnce()
            throws Exception {

        AgentPlannerService agentPlannerService =
                mock(AgentPlannerService.class);

        ProjectService projectService =
                mock(ProjectService.class);

        CodeAgentService codeAgentService =
                mock(CodeAgentService.class);

        MultiErrorFixService multiErrorFixService =
                mock(MultiErrorFixService.class);

        UniversalAgentService service =
                new UniversalAgentService(
                        agentPlannerService,
                        projectService,
                        codeAgentService,
                        multiErrorFixService
                );

        String originalRequest =
                "Rename ProductController parameter.";

        Long projectId = 80L;
        Long conversationId = 500L;

        AgentPlannerService.AgentPlanResult plan =
                mock(
                        AgentPlannerService.AgentPlanResult.class
                );

        when(plan.isSuccess())
                .thenReturn(true);

        when(plan.getAction())
                .thenReturn("CODE_AGENT");

        when(plan.isConfirmationRequired())
                .thenReturn(true);

        when(plan.getCapabilities())
                .thenReturn(
                        List.of("CODE_EDIT_SELECTED")
                );

        when(
                agentPlannerService.createPlan(
                        originalRequest
                )
        ).thenReturn(plan);

        when(
                projectService.resolveProjectPath(
                        projectId
                )
        ).thenReturn(
                "C:/test-project"
        );

        CodeAgentService.CodeEditResult editResult =
                mock(
                        CodeAgentService.CodeEditResult.class
                );

        when(editResult.isSuccess())
                .thenReturn(true);

        when(editResult.getMessage())
                .thenReturn("Code edit completed.");

        when(editResult.getFilePath())
                .thenReturn(
                        "src/main/java/com/example/ProductController.java"
                );

        when(editResult.getChangedFiles())
                .thenReturn(
                        List.of(
                                "src/main/java/com/example/ProductController.java"
                        )
                );

        CountDownLatch executionStarted =
                new CountDownLatch(1);

        CountDownLatch allowExecutionToFinish =
                new CountDownLatch(1);

        when(
                codeAgentService.autoFix(
                        "C:/test-project",
                        originalRequest
                )
        ).thenAnswer(invocation -> {

            executionStarted.countDown();

            assertTrue(
                    allowExecutionToFinish.await(
                            5,
                            TimeUnit.SECONDS
                    )
            );

            return editResult;
        });

        UniversalAgentService.AgentResult confirmationResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                originalRequest,
                                projectId,
                                conversationId
                        )
                );

        assertTrue(
                confirmationResult.isConfirmationRequired()
        );

        Thread firstConfirmation =
                new Thread(
                        () -> service.execute(
                                new UniversalAgentService.AgentRequest(
                                        "confirm",
                                        projectId,
                                        conversationId
                                )
                        )
                );

        firstConfirmation.start();

        assertTrue(
                executionStarted.await(
                        5,
                        TimeUnit.SECONDS
                )
        );

        UniversalAgentService.AgentResult duplicateResult =
                service.execute(
                        new UniversalAgentService.AgentRequest(
                                "confirm",
                                projectId,
                                conversationId
                        )
                );

        assertNotNull(duplicateResult);

        assertFalse(
                duplicateResult.isSuccess()
        );

        allowExecutionToFinish.countDown();

        firstConfirmation.join(5000);

        verify(
                agentPlannerService,
                times(1)
        ).createPlan(
                originalRequest
        );

        verify(
                codeAgentService,
                times(1)
        ).autoFix(
                "C:/test-project",
                originalRequest
        );
    }
}