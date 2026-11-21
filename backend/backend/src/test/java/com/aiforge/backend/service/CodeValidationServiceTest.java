package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import java.nio.file.Files;
import java.nio.file.FileSystemException;

class CodeValidationServiceTest {

    @TempDir
    Path tempDir;


    @Test
    void shouldRejectFrontendValidationPathWithControlCharacter() {

        CodeValidationService service =
                new CodeValidationService();

        CodeValidationService.ValidationResult result =
                service.validateFrontendFile(
                        tempDir.toString(),
                        "App\n.jsx"
                );

        assertFalse(
                result.isSuccess()
        );
    }

    @Test
    void shouldRejectFrontendValidationSymlinkOutsideProject()
            throws Exception {

        Path outsideDir =
                Files.createTempDirectory(
                        "aiforge-validation-outside-"
                );

        Path outsideFile =
                outsideDir.resolve("Outside.jsx");

        Files.writeString(
                outsideFile,
                "export default function Outside() {}"
        );


        Path symlink =
                tempDir.resolve("Linked.jsx");


        try {

            Files.createSymbolicLink(
                    symlink,
                    outsideFile
            );

        } catch (
                UnsupportedOperationException
                | FileSystemException e
        ) {

            // Windows par symlink permission na ho
            // to test safely skip.
            return;
        }


        CodeValidationService service =
                new CodeValidationService();


        CodeValidationService.ValidationResult result =
                service.validateFrontendFile(
                        tempDir.toString(),
                        "Linked.jsx"
                );


        assertFalse(
                result.isSuccess()
        );


        Files.deleteIfExists(outsideFile);
        Files.deleteIfExists(outsideDir);
    }
}