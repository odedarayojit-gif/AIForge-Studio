package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchFixSafeEditTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldApplySafeEditCreateBackupAndRestore() throws Exception {

        Path sourceFile =
                tempDir.resolve("DemoService.java");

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

        String changedContent = """
                public class DemoService {

                    public String hello(String name) {
                        return "Hello " + name + "!";
                    }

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


        SecretProtectionService secretProtectionService =
                new SecretProtectionService();

        ProjectFileEditService projectFileEditService =
                new ProjectFileEditService(
                        secretProtectionService
                );

        BatchFixSafetyValidatorService safetyValidator =
                new BatchFixSafetyValidatorService();

        BatchFixApplyService applyService =
                new BatchFixApplyService(
                        projectFileEditService,
                        null,
                        null,
                        safetyValidator
                );


        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        "DemoService.java",
                        changedContent
                );


        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Fix greeting output",
                        List.of(edit)
                );


        BatchFixApplyService.BatchApplyResult result =
                applyService.applyProposal(
                        tempDir.toString(),
                        proposal,
                        false
                );


        assertTrue(
                result.isSuccess(),
                "Safe edit should be applied successfully."
        );

        assertTrue(
                result.isChangesAttempted(),
                "Safe edit should report changes attempted."
        );

        assertEquals(
                1,
                result.getFiles().size(),
                "Exactly one file should be applied."
        );


        BatchFixApplyService.AppliedFile appliedFile =
                result.getFiles().get(0);


        assertNotNull(
                appliedFile.getBackupId(),
                "Backup ID must be created."
        );


        String changedDiskContent =
                Files.readString(
                        sourceFile,
                        StandardCharsets.UTF_8
                );


        assertEquals(
                changedContent,
                changedDiskContent,
                "File should contain the new content."
        );


        Path backupDirectory =
                tempDir.resolve(
                        ".aiforge-backups"
                );


        assertTrue(
                Files.exists(backupDirectory),
                "Backup directory should exist."
        );


        Path backupFile =
                backupDirectory.resolve(
                        appliedFile.getBackupId()
                );


        assertTrue(
                Files.exists(backupFile),
                "Backup file should exist."
        );


        projectFileEditService.restoreBackup(
                tempDir.toString(),
                appliedFile.getFilePath(),
                appliedFile.getBackupId()
        );


        String restoredContent =
                Files.readString(
                        sourceFile,
                        StandardCharsets.UTF_8
                );


        assertEquals(
                originalContent,
                restoredContent,
                "Rollback should restore the original content."
        );


        assertFalse(
                restoredContent.equals(changedContent),
                "Rollback must remove the changed content."
        );
    }
}