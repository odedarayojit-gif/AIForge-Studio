package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class BatchFixApplySafetyTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldRejectDestructivePublicMethodRemovalBeforeFileWrite()
            throws Exception {

        Path sourceFile =
                tempDir.resolve(
                        "DemoService.java"
                );

        String originalContent = """
                public class DemoService {

                    public String hello(String name) {
                        return "Hello " + name;
                    }

                    public String keepMethod() {
                        return "keep";
                    }
                }
                """;

        String destructiveContent = """
                public class DemoService {

                    public String keepMethod() {
                        return "keep";
                    }
                }
                """;

        Files.writeString(
                sourceFile,
                originalContent,
                StandardCharsets.UTF_8
        );


        BatchFixSafetyValidatorService validator =
                new BatchFixSafetyValidatorService();


        /*
         * Other dependencies are intentionally null.
         *
         * The safety validator must reject the proposal
         * before ProjectFileEditService is ever called.
         */
        BatchFixApplyService applyService =
                new BatchFixApplyService(
                        null,
                        null,
                        null,
                        validator
                );


        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "DemoService.java",
                        destructiveContent
                );


        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Remove hello method",
                        List.of(edit)
                );


        BatchFixApplyService.BatchApplyResult result =
                applyService.applyProposal(
                        tempDir.toString(),
                        proposal,
                        false
                );


        String afterContent =
                Files.readString(
                        sourceFile,
                        StandardCharsets.UTF_8
                );


        assertFalse(
                result.isSuccess(),
                "Destructive proposal must be rejected."
        );

        assertFalse(
                result.isChangesAttempted(),
                "Rejected proposal must not attempt file changes."
        );

        assertEquals(
                originalContent,
                afterContent,
                "File must remain unchanged after safety rejection."
        );
    }
}