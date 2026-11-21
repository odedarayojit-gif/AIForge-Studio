package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProjectFileEditServiceTest {

    @TempDir
    Path tempDir;


    // =========================================================
    // 1. NORMAL FILE UPDATE
    // =========================================================

    @Test
    void shouldUpdateAllowedFileInsideProject()
            throws Exception {

        Path file =
                tempDir.resolve("App.jsx");

        Files.writeString(
                file,
                "const message = \"Old\";",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        service.updateFile(
                tempDir.toString(),
                "App.jsx",
                "const message = \"New\";"
        );


        String result =
                Files.readString(
                        file,
                        StandardCharsets.UTF_8
                );


        assertEquals(
                "const message = \"New\";",
                result
        );
    }

    @Test
    void shouldRejectUpdateTargetPathWithControlCharacter() {

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );

        String invalidTargetPath =
                "App\n.jsx";

        assertThrows(
                SecurityException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                invalidTargetPath,
                                "export default function App() {}"
                        )
        );
    }

    @Test
    void shouldRejectTargetPathWithControlCharacter() {

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );

        String invalidTargetPath =
                "App\n.jsx";

        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                invalidTargetPath,
                                "20260906__App.jsx.bak"
                        )
        );
    }

    @Test
    void shouldRejectBackupIdWithControlCharacter() {

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );

        String invalidBackupId =
                "20260906__App.jsx\n.bak";

        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                invalidBackupId
                        )
        );
    }

    @Test
    void shouldRejectOversizedBackupId() {

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );

        String oversizedBackupId =
                "a".repeat(252) + ".bak";

        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                oversizedBackupId
                        )
        );
    }

    @Test
    void shouldKeepMaximumTwentyBackups()
            throws Exception {

        Path file =
                tempDir.resolve("App.jsx");

        Files.writeString(
                file,
                "const value = 0;",
                StandardCharsets.UTF_8
        );

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );

        for (int i = 1; i <= 25; i++) {

            service.updateFile(
                    tempDir.toString(),
                    "App.jsx",
                    "const value = " + i + ";"
            );

            Thread.sleep(5);
        }

        Path backupDir =
                tempDir.resolve(".aiforge-backups");

        long backupCount;

        try (var stream = Files.list(backupDir)) {

            backupCount =
                    stream
                            .filter(Files::isRegularFile)
                            .filter(
                                    path ->
                                            path
                                                    .getFileName()
                                                    .toString()
                                                    .endsWith(".bak")
                            )
                            .count();
        }

        assertEquals(
                20,
                backupCount
        );
    }

    // =========================================================
    // 2. BLOCKED DIRECTORY
    // =========================================================

    @Test
    void shouldRejectEditInsideBlockedDirectory()
            throws Exception {

        Path blockedDir =
                tempDir.resolve("node_modules");

        Files.createDirectories(
                blockedDir
        );


        Path file =
                blockedDir.resolve("test.js");

        Files.writeString(
                file,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "node_modules/test.js",
                                "const value = 2;"
                        )
        );
    }


    // =========================================================
    // 3. PATH TRAVERSAL
    // =========================================================

    @Test
    void shouldRejectPathTraversalOutsideProject()
            throws Exception {

        Path outsideFile =
                tempDir
                        .getParent()
                        .resolve("outside-test.js");


        Files.writeString(
                outsideFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "../outside-test.js",
                                "const value = 2;"
                        )
        );
    }


    // =========================================================
    // 4. BACKUP OUTSIDE ALLOWED DIRECTORY
    // =========================================================

    @Test
    void shouldRejectInvalidBackupIdPathTraversal()
            throws Exception {

        Path targetFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                targetFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );

        Path backupDir =
                tempDir.resolve(".aiforge-backups");

        Files.createDirectories(
                backupDir
        );

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );

        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                "../outside-backup.bak"
                        )
        );
    }

    // =========================================================
    // 5. SECRET PRESERVATION DURING ACTUAL EDIT
    // =========================================================

    @Test
    void shouldPreserveSecretDuringFileEdit()
            throws Exception {

        Path file =
                tempDir.resolve("Config.js");


        String original =
                "const password = \"FAKE_SECRET_12345\";\n"
                        + "const message = \"Old\";";


        Files.writeString(
                file,
                original,
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        String proposedContent =
                "const password = \"[AIFORGE_SECRET_1]\";\n"
                        + "const message = \"New\";";


        service.updateFile(
                tempDir.toString(),
                "Config.js",
                proposedContent
        );


        String result =
                Files.readString(
                        file,
                        StandardCharsets.UTF_8
                );


        assertEquals(
                "const password = \"FAKE_SECRET_12345\";\n"
                        + "const message = \"New\";",
                result
        );
    }


    // =========================================================
    // 6. BACKUP OF FILE-A CANNOT RESTORE FILE-B
    // =========================================================

    @Test
    void shouldRejectBackupRestoreToDifferentTargetFile()
            throws Exception {

        Path fileA =
                tempDir.resolve("FileA.js");

        Path fileB =
                tempDir.resolve("FileB.js");


        Files.writeString(
                fileA,
                "const value = \"A\";",
                StandardCharsets.UTF_8
        );

        Files.writeString(
                fileB,
                "const value = \"B\";",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        ProjectFileEditService.EditResult editResult =
                service.updateFile(
                        tempDir.toString(),
                        "FileA.js",
                        "const value = \"A2\";"
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "FileB.js",
                                editResult.getBackupId()
                        )
        );
    }


    // =========================================================
    // 7. VALID BACKUP RESTORE
    // =========================================================

    @Test
    void shouldRestoreValidBackupSuccessfully()
            throws Exception {

        Path file =
                tempDir.resolve("App.jsx");


        Files.writeString(
                file,
                "const value = \"Original\";",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        ProjectFileEditService.EditResult editResult =
                service.updateFile(
                        tempDir.toString(),
                        "App.jsx",
                        "const value = \"Changed\";"
                );


        service.restoreBackup(
                tempDir.toString(),
                "App.jsx",
                editResult.getBackupId()
        );


        String restored =
                Files.readString(
                        file,
                        StandardCharsets.UTF_8
                );


        assertEquals(
                "const value = \"Original\";",
                restored
        );
    }


    // =========================================================
    // 8. BLOCKED DIRECTORY CASE INSENSITIVE
    // =========================================================

    @Test
    void shouldRejectBlockedDirectoryCaseInsensitive()
            throws Exception {

        Path blockedDir =
                tempDir.resolve("NODE_MODULES");

        Files.createDirectories(
                blockedDir
        );


        Path file =
                blockedDir.resolve("test.js");

        Files.writeString(
                file,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "NODE_MODULES/test.js",
                                "const value = 2;"
                        )
        );
    }


    // =========================================================
    // 9. UNSUPPORTED EXTENSION
    // =========================================================

    @Test
    void shouldRejectUnsupportedFileExtension()
            throws Exception {

        Path file =
                tempDir.resolve("malware.exe");

        Files.writeString(
                file,
                "fake binary content",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "malware.exe",
                                "changed content"
                        )
        );
    }


    // =========================================================
    // 10. NULL CONTENT
    // =========================================================

    @Test
    void shouldRejectNullContent()
            throws Exception {

        Path file =
                tempDir.resolve("App.jsx");

        Files.writeString(
                file,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "App.jsx",
                                null
                        )
        );
    }


    // =========================================================
    // 11. MISSING TARGET FILE
    // =========================================================

    @Test
    void shouldRejectMissingFile()
            throws Exception {

        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                RuntimeException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "Missing.jsx",
                                "const value = 1;"
                        )
        );
    }


    // =========================================================
    // 12. MISSING BACKUP FILE
    // =========================================================

    @Test
    void shouldRejectMissingBackupFile()
            throws Exception {

        Path targetFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                targetFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        Path backupDir =
                tempDir.resolve(".aiforge-backups");

        Files.createDirectories(
                backupDir
        );


        Path missingBackup =
                backupDir.resolve(
                        "20260906-000000-000__App.jsx.bak"
                );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                RuntimeException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                missingBackup
                                        .getFileName()
                                        .toString()
                        )
        );

    }


    // =========================================================
    // 13. WRONG BACKUP TARGET NAME
    // =========================================================

    @Test
    void shouldRejectBackupWithWrongTargetName()
            throws Exception {

        Path targetFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                targetFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        Path backupDir =
                tempDir.resolve(".aiforge-backups");

        Files.createDirectories(
                backupDir
        );


        Path wrongBackup =
                backupDir.resolve(
                        "20260906-000000-000__Other.jsx.bak"
                );

        Files.writeString(
                wrongBackup,
                "const value = 99;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                wrongBackup
                                        .getFileName()
                                        .toString()
                        )
        );
    }


    // =========================================================
    // 14. BACKUP WITHOUT .BAK EXTENSION
    // =========================================================

    @Test
    void shouldRejectBackupWithoutBakExtension()
            throws Exception {

        Path targetFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                targetFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        Path backupDir =
                tempDir.resolve(".aiforge-backups");

        Files.createDirectories(
                backupDir
        );


        Path invalidBackup =
                backupDir.resolve(
                        "20260906-000000-000__App.jsx.txt"
                );

        Files.writeString(
                invalidBackup,
                "const value = 99;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                invalidBackup
                                        .getFileName()
                                        .toString()
                        )
        );
    }


    // =========================================================
    // 15. TARGET SYMLINK ESCAPE
    // =========================================================

    @Test
    void shouldRejectSymlinkTargetOutsideProject()
            throws Exception {

        Path outsideFile =
                tempDir
                        .getParent()
                        .resolve("outside-real.js");

        Files.writeString(
                outsideFile,
                "const value = 1;",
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

            return;
        }


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.updateFile(
                                tempDir.toString(),
                                "Linked.js",
                                "const value = 2;"
                        )
        );
    }


    // =========================================================
    // 16. BACKUP FILE SYMLINK ESCAPE
    // =========================================================

    @Test
    void shouldRejectSymlinkBackupOutsideProject()
            throws Exception {

        Path targetFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                targetFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        Path backupDir =
                tempDir.resolve(".aiforge-backups");

        Files.createDirectories(
                backupDir
        );


        Path outsideBackup =
                tempDir
                        .getParent()
                        .resolve("outside-backup.bak");

        Files.writeString(
                outsideBackup,
                "const value = 99;",
                StandardCharsets.UTF_8
        );


        Path symlinkBackup =
                backupDir.resolve(
                        "20260906-000000-000__App.jsx.bak"
                );


        try {

            Files.createSymbolicLink(
                    symlinkBackup,
                    outsideBackup
            );

        } catch (
                UnsupportedOperationException
                | java.nio.file.FileSystemException e
        ) {

            return;
        }


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                symlinkBackup
                                        .getFileName()
                                        .toString()
                        )
        );
    }


    // =========================================================
    // 17. BACKUP DIRECTORY SYMLINK ESCAPE
    // =========================================================

    @Test
    void shouldRejectSymlinkBackupDirectoryOutsideProject()
            throws Exception {

        Path targetFile =
                tempDir.resolve("App.jsx");

        Files.writeString(
                targetFile,
                "const value = 1;",
                StandardCharsets.UTF_8
        );


        Path outsideBackupDir =
                tempDir
                        .getParent()
                        .resolve("outside-backup-dir");

        Files.createDirectories(
                outsideBackupDir
        );


        Path backupDir =
                tempDir.resolve(
                        ".aiforge-backups"
                );


        try {

            Files.createSymbolicLink(
                    backupDir,
                    outsideBackupDir
            );

        } catch (
                UnsupportedOperationException
                | java.nio.file.FileSystemException e
        ) {

            return;
        }


        Path backupFile =
                outsideBackupDir.resolve(
                        "20260906-000000-000__App.jsx.bak"
                );

        Files.writeString(
                backupFile,
                "const value = 99;",
                StandardCharsets.UTF_8
        );


        ProjectFileEditService service =
                new ProjectFileEditService(
                        new SecretProtectionService()
                );


        assertThrows(
                SecurityException.class,
                () ->
                        service.restoreBackup(
                                tempDir.toString(),
                                "App.jsx",
                                backupFile
                                        .getFileName()
                                        .toString()
                        )
        );
    }
}