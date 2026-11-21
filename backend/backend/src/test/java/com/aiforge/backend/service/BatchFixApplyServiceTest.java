package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchFixApplyServiceTest {

    @Test
    void shouldNotApplyChangesWhenSafetyValidationFails() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.rejected(
                        "Unsafe change"
                )
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Unsafe proposal",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertFalse(result.isSuccess());

        assertFalse(
                result.isChangesAttempted()
        );

        verify(
                projectFileEditService,
                never()
        ).updateFile(
                anyString(),
                anyString(),
                anyString()
        );
    }


    @Test
    void shouldApplyChangesWhenSafetyValidationPasses() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult editResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                editResult.getFilePath()
        ).thenReturn(
                "src/main/java/TestService.java"
        );

        when(
                editResult.getBackupId()
        ).thenReturn(
                "backup-1"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        anyString(),
                        anyString()
                )
        ).thenReturn(
                editResult
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {

                            public String getName() {
                                return "new";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Safe proposal",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertTrue(result.isSuccess());

        assertTrue(
                result.isChangesAttempted()
        );

        assertEquals(
                1,
                result.getFiles().size()
        );

        assertEquals(
                "src/main/java/TestService.java",
                result.getFiles()
                        .get(0)
                        .getFilePath()
        );

        verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/TestService.java"),
                anyString()
        );

        verify(
                projectFileEditService,
                never()
        ).restoreBackup(
                anyString(),
                anyString(),
                anyString()
        );
    }


    @Test
    void shouldRollbackWhenFrontendBuildFails() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult editResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                editResult.getFilePath()
        ).thenReturn(
                "frontend/src/App.jsx"
        );

        when(
                editResult.getBackupId()
        ).thenReturn(
                "backup-frontend-1"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        anyString(),
                        anyString()
                )
        ).thenReturn(
                editResult
        );

        CodeValidationService.ValidationResult failedBuild =
                mock(
                        CodeValidationService.ValidationResult.class
                );

        when(
                failedBuild.isSuccess()
        ).thenReturn(false);

        when(
                failedBuild.getOutput()
        ).thenReturn(
                "Frontend build failed"
        );

        when(
                codeValidationService.validateFrontend(
                        anyString()
                )
        ).thenReturn(
                failedBuild
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/App.jsx",
                        """
                        export default function App() {
                            return <div>Updated</div>;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Frontend build failure",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        true
                );

        assertFalse(
                result.isSuccess()
        );

        assertTrue(
                result.isChangesAttempted()
        );

        verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("frontend/src/App.jsx"),
                anyString()
        );

        verify(
                codeValidationService
        ).validateFrontend(
                anyString()
        );

        verify(
                projectFileEditService
        ).restoreBackup(
                anyString(),
                eq("frontend/src/App.jsx"),
                eq("backup-frontend-1")
        );
    }


    @Test
    void shouldNotRunFullBuildWhenDisabled() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult editResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                editResult.getFilePath()
        ).thenReturn(
                "frontend/src/App.jsx"
        );

        when(
                editResult.getBackupId()
        ).thenReturn(
                "backup-2"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        anyString(),
                        anyString()
                )
        ).thenReturn(
                editResult
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/App.jsx",
                        """
                        export default function App() {
                            return <div>Updated</div>;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Build disabled",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertTrue(
                result.isSuccess()
        );

        verify(
                codeValidationService,
                never()
        ).validateFrontend(
                anyString()
        );

        verify(
                projectBuildService,
                never()
        ).runMavenBuild(
                any()
        );
    }
    @Test
    void shouldApplyAllFilesWhenSafetyValidationPasses() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult firstResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                firstResult.getFilePath()
        ).thenReturn(
                "src/main/java/TestService.java"
        );

        when(
                firstResult.getBackupId()
        ).thenReturn(
                "backup-1"
        );

        ProjectFileEditService.EditResult secondResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                secondResult.getFilePath()
        ).thenReturn(
                "src/main/java/TestController.java"
        );

        when(
                secondResult.getBackupId()
        ).thenReturn(
                "backup-2"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/TestService.java"),
                        anyString()
                )
        ).thenReturn(
                firstResult
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/TestController.java"),
                        anyString()
                )
        ).thenReturn(
                secondResult
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal firstEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestService.java",
                        """
                        public class TestService {
    
                            public String getName() {
                                return "updated";
                            }
                        }
                        """
                );

        BatchFixExecutorService.FileEditProposal secondEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/TestController.java",
                        """
                        public class TestController {
    
                            public String getUser() {
                                return "updated";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Two file update",
                        List.of(
                                firstEdit,
                                secondEdit
                        )
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertTrue(
                result.isSuccess()
        );

        assertTrue(
                result.isChangesAttempted()
        );

        assertEquals(
                2,
                result.getFiles().size()
        );

        verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/TestService.java"),
                anyString()
        );

        verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/TestController.java"),
                anyString()
        );

        verify(
                projectFileEditService,
                never()
        ).restoreBackup(
                anyString(),
                anyString(),
                anyString()
        );
    }
    @Test
    void shouldRollbackAlreadyAppliedFilesWhenLaterFileFails() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult firstResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                firstResult.getFilePath()
        ).thenReturn(
                "src/main/java/A.java"
        );

        when(
                firstResult.getBackupId()
        ).thenReturn(
                "backup-A"
        );

        ProjectFileEditService.EditResult secondResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                secondResult.getFilePath()
        ).thenReturn(
                "src/main/java/B.java"
        );

        when(
                secondResult.getBackupId()
        ).thenReturn(
                "backup-B"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/A.java"),
                        anyString()
                )
        ).thenReturn(
                firstResult
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/B.java"),
                        anyString()
                )
        ).thenReturn(
                secondResult
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/C.java"),
                        anyString()
                )
        ).thenThrow(
                new RuntimeException(
                        "Third file write failed"
                )
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal firstEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/A.java",
                        """
                        public class A {
                        }
                        """
                );

        BatchFixExecutorService.FileEditProposal secondEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/B.java",
                        """
                        public class B {
                        }
                        """
                );

        BatchFixExecutorService.FileEditProposal thirdEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/C.java",
                        """
                        public class C {
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Partial failure",
                        List.of(
                                firstEdit,
                                secondEdit,
                                thirdEdit
                        )
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertFalse(
                result.isSuccess()
        );

        assertTrue(
                result.isChangesAttempted()
        );

        assertEquals(
                2,
                result.getFiles().size()
        );

        var inOrder =
                inOrder(
                        projectFileEditService
                );

        inOrder.verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/A.java"),
                anyString()
        );

        inOrder.verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/B.java"),
                anyString()
        );

        inOrder.verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/C.java"),
                anyString()
        );

        inOrder.verify(
                projectFileEditService
        ).restoreBackup(
                anyString(),
                eq("src/main/java/B.java"),
                eq("backup-B")
        );

        inOrder.verify(
                projectFileEditService
        ).restoreBackup(
                anyString(),
                eq("src/main/java/A.java"),
                eq("backup-A")
        );
    }
    @Test
    void shouldRollbackWhenBackendBuildFails() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult editResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                editResult.getFilePath()
        ).thenReturn(
                "backend/src/main/java/com/aiforge/backend/TestService.java"
        );

        when(
                editResult.getBackupId()
        ).thenReturn(
                "backup-backend-1"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        anyString(),
                        anyString()
                )
        ).thenReturn(
                editResult
        );

        ProjectBuildService.BuildResult failedBuild =
                mock(
                        ProjectBuildService.BuildResult.class
                );

        when(
                failedBuild.isSuccess()
        ).thenReturn(false);

        when(
                failedBuild.getOutput()
        ).thenReturn(
                "Backend Maven build failed"
        );

        when(
                projectBuildService.runMavenBuild(
                        any(Path.class)
                )
        ).thenReturn(
                failedBuild
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "backend/src/main/java/com/aiforge/backend/TestService.java",
                        """
                        package com.aiforge.backend;
    
                        public class TestService {
    
                            public String getName() {
                                return "updated";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Backend build failure",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        true
                );

        assertFalse(
                result.isSuccess()
        );

        assertTrue(
                result.isChangesAttempted()
        );

        verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("backend/src/main/java/com/aiforge/backend/TestService.java"),
                anyString()
        );

        verify(
                projectBuildService
        ).runMavenBuild(
                any(Path.class)
        );

        verify(
                projectFileEditService
        ).restoreBackup(
                anyString(),
                eq("backend/src/main/java/com/aiforge/backend/TestService.java"),
                eq("backup-backend-1")
        );
    }
    @Test
    void shouldRejectNullProposal() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        assertThrows(
                RuntimeException.class,
                () ->
                        service.applyProposal(
                                "C:\\temp\\project",
                                null,
                                false
                        )
        );

        verifyNoInteractions(
                safetyValidator
        );

        verifyNoInteractions(
                projectFileEditService
        );
    }
    @Test
    void shouldAcceptProposalWithNoEdits() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Nothing to change",
                        List.of()
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        true
                );

        assertTrue(
                result.isSuccess()
        );

        assertFalse(
                result.isChangesAttempted()
        );

        assertTrue(
                result.getFiles().isEmpty()
        );

        verifyNoInteractions(
                safetyValidator
        );

        verifyNoInteractions(
                projectFileEditService
        );

        verifyNoInteractions(
                codeValidationService
        );

        verifyNoInteractions(
                projectBuildService
        );
    }
    @Test
    void shouldNotRollbackWhenFirstFileFails() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/A.java"),
                        anyString()
                )
        ).thenThrow(
                new RuntimeException(
                        "First file write failed"
                )
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/A.java",
                        """
                        public class A {
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "First file failure",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertFalse(
                result.isSuccess()
        );

        assertFalse(
                result.getFiles().size() > 0
        );

        verify(
                projectFileEditService
        ).updateFile(
                anyString(),
                eq("src/main/java/A.java"),
                anyString()
        );

        verify(
                projectFileEditService,
                never()
        ).restoreBackup(
                anyString(),
                anyString(),
                anyString()
        );
    }
    @Test
    void shouldStillReturnFailureWhenRollbackFails() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult editResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                editResult.getFilePath()
        ).thenReturn(
                "src/main/java/A.java"
        );

        when(
                editResult.getBackupId()
        ).thenReturn(
                "backup-A"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/A.java"),
                        anyString()
                )
        ).thenReturn(
                editResult
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("src/main/java/B.java"),
                        anyString()
                )
        ).thenThrow(
                new RuntimeException(
                        "Second file write failed"
                )
        );

        doThrow(
                new RuntimeException(
                        "Rollback failed"
                )
        ).when(
                projectFileEditService
        ).restoreBackup(
                anyString(),
                eq("src/main/java/A.java"),
                eq("backup-A")
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal firstEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/A.java",
                        """
                        public class A {
                        }
                        """
                );

        BatchFixExecutorService.FileEditProposal secondEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/B.java",
                        """
                        public class B {
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Rollback failure",
                        List.of(
                                firstEdit,
                                secondEdit
                        )
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertFalse(
                result.isSuccess()
        );

        assertTrue(
                result.isChangesAttempted()
        );

        assertEquals(
                1,
                result.getFiles().size()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "Batch fix failed"
                        )
        );

        verify(
                projectFileEditService
        ).restoreBackup(
                anyString(),
                eq("src/main/java/A.java"),
                eq("backup-A")
        );
    }
    @Test
    void shouldUseFullBuildByDefault() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult editResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                editResult.getFilePath()
        ).thenReturn(
                "frontend/src/App.jsx"
        );

        when(
                editResult.getBackupId()
        ).thenReturn(
                "backup-default"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        anyString(),
                        anyString()
                )
        ).thenReturn(
                editResult
        );

        CodeValidationService.ValidationResult frontendBuild =
                mock(
                        CodeValidationService.ValidationResult.class
                );

        when(
                frontendBuild.isSuccess()
        ).thenReturn(true);

        when(
                codeValidationService.validateFrontend(
                        anyString()
                )
        ).thenReturn(
                frontendBuild
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/App.jsx",
                        """
                        export default function App() {
                            return <div>Updated</div>;
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Default build",
                        List.of(edit)
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal
                );

        assertTrue(
                result.isSuccess()
        );

        verify(
                codeValidationService
        ).validateFrontend(
                anyString()
        );
    }
    @Test
    void shouldRunBothFrontendAndBackendBuildsForMixedProposal() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        when(
                safetyValidator.validateProposal(
                        anyString(),
                        any(BatchFixExecutorService.BatchFixProposal.class)
                )
        ).thenReturn(
                BatchFixSafetyValidatorService.ValidationResult.accepted(
                        "Safety passed"
                )
        );

        ProjectFileEditService.EditResult frontendResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                frontendResult.getFilePath()
        ).thenReturn(
                "frontend/src/App.jsx"
        );

        when(
                frontendResult.getBackupId()
        ).thenReturn(
                "backup-frontend"
        );

        ProjectFileEditService.EditResult backendResult =
                mock(ProjectFileEditService.EditResult.class);

        when(
                backendResult.getFilePath()
        ).thenReturn(
                "backend/src/main/java/com/aiforge/backend/TestService.java"
        );

        when(
                backendResult.getBackupId()
        ).thenReturn(
                "backup-backend"
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("frontend/src/App.jsx"),
                        anyString()
                )
        ).thenReturn(
                frontendResult
        );

        when(
                projectFileEditService.updateFile(
                        anyString(),
                        eq("backend/src/main/java/com/aiforge/backend/TestService.java"),
                        anyString()
                )
        ).thenReturn(
                backendResult
        );

        CodeValidationService.ValidationResult frontendBuild =
                mock(
                        CodeValidationService.ValidationResult.class
                );

        when(
                frontendBuild.isSuccess()
        ).thenReturn(true);

        when(
                codeValidationService.validateFrontend(
                        anyString()
                )
        ).thenReturn(
                frontendBuild
        );

        ProjectBuildService.BuildResult backendBuild =
                mock(
                        ProjectBuildService.BuildResult.class
                );

        when(
                backendBuild.isSuccess()
        ).thenReturn(true);

        when(
                projectBuildService.runMavenBuild(
                        any(Path.class)
                )
        ).thenReturn(
                backendBuild
        );

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal frontendEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "frontend/src/App.jsx",
                        """
                        export default function App() {
                            return <div>Updated</div>;
                        }
                        """
                );

        BatchFixExecutorService.FileEditProposal backendEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "backend/src/main/java/com/aiforge/backend/TestService.java",
                        """
                        package com.aiforge.backend;
    
                        public class TestService {
    
                            public String getName() {
                                return "updated";
                            }
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Mixed frontend backend edit",
                        List.of(
                                frontendEdit,
                                backendEdit
                        )
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        true
                );

        assertTrue(
                result.isSuccess()
        );

        assertEquals(
                2,
                result.getFiles().size()
        );

        verify(
                codeValidationService
        ).validateFrontend(
                anyString()
        );

        verify(
                projectBuildService
        ).runMavenBuild(
                any(Path.class)
        );

        verify(
                projectFileEditService,
                never()
        ).restoreBackup(
                anyString(),
                anyString(),
                anyString()
        );
    }
    @Test
    void shouldPerformZeroWritesWhenProposalContainsInvalidEdit() {

        ProjectFileEditService projectFileEditService =
                mock(ProjectFileEditService.class);

        CodeValidationService codeValidationService =
                mock(CodeValidationService.class);

        ProjectBuildService projectBuildService =
                mock(ProjectBuildService.class);

        BatchFixSafetyValidatorService safetyValidator =
                mock(BatchFixSafetyValidatorService.class);

        BatchFixApplyService service =
                new BatchFixApplyService(
                        projectFileEditService,
                        codeValidationService,
                        projectBuildService,
                        safetyValidator
                );

        BatchFixExecutorService.FileEditProposal validEdit =
                new BatchFixExecutorService.FileEditProposal(
                        "src/main/java/A.java",
                        """
                        public class A {
                        }
                        """
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Mixed valid and invalid proposal",
                        java.util.Arrays.asList(
                                validEdit,
                                null
                        )
                );

        BatchFixApplyService.BatchApplyResult result =
                service.applyProposal(
                        "C:\\temp\\project",
                        proposal,
                        false
                );

        assertFalse(
                result.isSuccess()
        );

        assertFalse(
                result.isChangesAttempted()
        );

        assertTrue(
                result.getMessage()
                        .contains(
                                "null file edit"
                        )
        );

        verify(
                projectFileEditService,
                never()
        ).updateFile(
                anyString(),
                anyString(),
                anyString()
        );

        verifyNoInteractions(
                safetyValidator
        );

        verifyNoInteractions(
                codeValidationService
        );

        verifyNoInteractions(
                projectBuildService
        );
    }
}