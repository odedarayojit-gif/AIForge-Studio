package com.aiforge.backend.service;

import com.aiforge.backend.ai.provider.AIProviderManager;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.aiforge.backend.ai.router.AITaskType;

class BatchFixExecutorServiceTest {

    @Test
    void shouldAcceptAuthorizedFileEdit() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Test root cause

                EDIT_FILE=src/main/java/TestService.java
                <<<CONTENT
                public class TestService {

                    public String getName() {
                        return "fixed";
                    }
                }
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                executor.createProposal(
                        context
                );

        assertNotNull(
                proposal
        );

        assertEquals(
                "Test root cause",
                proposal.getRootCause()
        );

        assertEquals(
                1,
                proposal.getEdits().size()
        );

        assertEquals(
                "src/main/java/TestService.java",
                proposal.getEdits()
                        .get(0)
                        .getFilePath()
        );

        assertTrue(
                proposal.getEdits()
                        .get(0)
                        .getCorrectedContent()
                        .contains(
                                "getName()"
                        )
        );
    }


    @Test
    void shouldRejectUnauthorizedFileEdit() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Unauthorized edit

                EDIT_FILE=src/main/java/SecretService.java
                <<<CONTENT
                public class SecretService {
                }
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                executor.createProposal(
                                        context
                                )
                );

        assertTrue(
                exception.getMessage()
                        .contains(
                                "unauthorized file"
                        )
        );
    }


    @Test
    void shouldRejectPathTraversalEdit() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Path traversal

                EDIT_FILE=../SecretService.java
                <<<CONTENT
                public class SecretService {
                }
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                executor.createProposal(
                                        context
                                )
                );

        assertTrue(
                exception.getMessage()
                        .contains(
                                "unsafe file path"
                        )
        );
    }


    @Test
    void shouldRejectDuplicateFileEdit() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );
        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Duplicate edit

                EDIT_FILE=src/main/java/TestService.java
                <<<CONTENT
                public class TestService {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestService.java
                <<<CONTENT
                public class TestService {
                    public String value() {
                        return "second";
                    }
                }
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                executor.createProposal(
                                        context
                                )
                );

        assertTrue(
                exception.getMessage()
                        .contains(
                                "duplicate edit"
                        )
        );
    }


    @Test
    void shouldAcceptNoEditsResponse() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                NO_EDITS

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        BatchFixExecutorService.BatchFixProposal proposal =
                executor.createProposal(
                        context
                );

        assertNotNull(
                proposal
        );

        assertTrue(
                proposal.getEdits().isEmpty()
        );
    }


    @Test
    void shouldRejectMissingContentOpeningMarker() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Malformed content

                EDIT_FILE=src/main/java/TestService.java
                public class TestService {
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                executor.createProposal(
                                        context
                                )
                );

        assertTrue(
                exception.getMessage()
                        .contains(
                                "Missing content block"
                        )
        );
    }


    @Test
    void shouldRejectMissingContentClosingMarker() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Malformed content

                EDIT_FILE=src/main/java/TestService.java
                <<<CONTENT
                public class TestService {
                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                executor.createProposal(
                                        context
                                )
                );

        assertTrue(
                exception.getMessage()
                        .contains(
                                "Missing closing CONTENT>>> marker"
                        )
        );
    }


    @Test
    void shouldRejectUnsafeContentOpeningMarker() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java"
                );

        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Malformed marker

                EDIT_FILE=src/main/java/TestService.java
                <<<CONTENT=ATTACK
                public class TestService {
                }
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        assertThrows(
                RuntimeException.class,
                () ->
                        executor.createProposal(
                                context
                        )
        );
    }


    @Test
    void shouldRejectTooManyFileEdits() {

        AIProviderManager aiProviderManager =
                mock(AIProviderManager.class);

        BatchFixContextService.BatchContext context =
                createContext(
                        "src/main/java/TestService.java",
                        "src/main/java/TestController.java",
                        "src/main/java/TestRepository.java",
                        "src/main/java/TestModel.java",
                        "src/main/java/TestConfig.java",
                        "src/main/java/TestHelper.java",
                        "src/main/java/TestExtra.java"
                );
        when(
                aiProviderManager.generateResponse(
                        anyList(),
                        eq(AITaskType.PROJECT_ERROR_FIX)
                )
        ).thenReturn(
                """
                ROOT_CAUSE=Too many edits

                EDIT_FILE=src/main/java/TestService.java
                <<<CONTENT
                public class TestService {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestController.java
                <<<CONTENT
                public class TestController {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestRepository.java
                <<<CONTENT
                public class TestRepository {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestModel.java
                <<<CONTENT
                public class TestModel {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestConfig.java
                <<<CONTENT
                public class TestConfig {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestHelper.java
                <<<CONTENT
                public class TestHelper {
                }
                CONTENT>>>

                EDIT_FILE=src/main/java/TestExtra.java
                <<<CONTENT
                public class TestExtra {
                }
                CONTENT>>>

                END
                """
        );

        BatchFixExecutorService executor =
                new BatchFixExecutorService(
                        aiProviderManager
                );

        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                executor.createProposal(
                                        context
                                )
                );

        assertTrue(
                exception.getMessage()
                        .contains(
                                "too many file edits"
                        )
        );
    }


    private BatchFixContextService.BatchContext createContext(
            String... editableFiles
    ) {

        BatchFixContextService.BatchContext context =
                mock(
                        BatchFixContextService.BatchContext.class
                );

        when(
                context.getPrimaryFile()
        ).thenReturn(
                editableFiles[0]
        );

        when(
                context.getErrorMessage()
        ).thenReturn(
                "Test error"
        );

        when(
                context.getEditableFiles()
        ).thenReturn(
                List.of(editableFiles)
        );

        when(
                context.getFiles()
        ).thenReturn(
                List.of()
        );

        when(
                context.getProjectInventory()
        ).thenReturn(
                null
        );

        when(
                context.getDependencyGraph()
        ).thenReturn(
                null
        );

        return context;
    }
}