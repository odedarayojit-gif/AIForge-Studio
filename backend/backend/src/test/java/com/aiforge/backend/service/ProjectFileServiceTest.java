package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectFileServiceTest {

    @TempDir
    Path tempDir;


    @Test
    void shouldRejectBlockedDirectoryBeforeRealPathResolution()
            throws Exception {

        Path blockedDir =
                tempDir.resolve("node_modules");

        Files.createDirectories(
                blockedDir
        );

        Path blockedFile =
                blockedDir.resolve("test.js");

        Files.writeString(
                blockedFile,
                "console.log('blocked');",
                StandardCharsets.UTF_8
        );

        ProjectFileService service =
                new ProjectFileService(
                        new SecretProtectionService()
                );

        assertThrows(
                SecurityException.class,
                () ->
                        service.readProjectFile(
                                tempDir.toString(),
                                "node_modules/test.js"
                        )
        );
    }

    @Test
    void shouldRejectReadPathWithControlCharacter() {

        ProjectFileService service =
                new ProjectFileService(
                        new SecretProtectionService()
                );

        String invalidPath =
                "App\n.jsx";

        assertThrows(
                SecurityException.class,
                () ->
                        service.readProjectFile(
                                tempDir.toString(),
                                invalidPath
                        )
        );
    }

    @Test
    void shouldNotListSymlinkFileOutsideProject()
            throws Exception {

        Path outsideDir =
                Files.createTempDirectory(
                        "aiforge-outside-"
                );

        Path outsideFile =
                outsideDir.resolve("Outside.js");

        Files.writeString(
                outsideFile,
                "console.log('outside');",
                StandardCharsets.UTF_8
        );

        Path symlink =
                tempDir.resolve("Linked.js");

        try {

            Files.createSymbolicLink(
                    symlink,
                    outsideFile
            );

        } catch (
                UnsupportedOperationException
                | java.nio.file.FileSystemException e
        ) {

            // Windows par symlink permission available na ho
            // to test safely skip ho jayega.
            return;
        }


        ProjectFileService service =
                new ProjectFileService(
                        new SecretProtectionService()
                );


        List<String> files =
                service.listProjectFiles(
                        tempDir.toString()
                );


        assertFalse(
                files.contains("Linked.js")
        );


        Files.deleteIfExists(
                outsideFile
        );

        Files.deleteIfExists(
                outsideDir
        );
    }

    @Test
    void shouldNotListFilesInsideBlockedDirectory()
            throws Exception {

        Path allowedFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                allowedFile,
                "export default function App() {}",
                StandardCharsets.UTF_8
        );


        Path blockedDir =
                tempDir.resolve("node_modules");

        Files.createDirectories(
                blockedDir
        );

        Path blockedFile =
                blockedDir.resolve("package.js");

        Files.writeString(
                blockedFile,
                "console.log('blocked');",
                StandardCharsets.UTF_8
        );


        ProjectFileService service =
                new ProjectFileService(
                        new SecretProtectionService()
                );


        List<String> files =
                service.listProjectFiles(
                        tempDir.toString()
                );


        assertTrue(
                files.contains("App.jsx")
        );

        assertFalse(
                files.contains("node_modules/package.js")
        );
    }
}