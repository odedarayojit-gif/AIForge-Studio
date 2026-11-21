package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GitCheckpointServiceTest {

    @TempDir
    Path tempDirectory;

    private final GitCheckpointService gitCheckpointService =
            new GitCheckpointService();

    @Test
    void shouldCreateCheckpointWithTrackedAndRelevantUntrackedFiles() throws Exception {

        Path project =
                createGitProject();

        Path trackedFile =
                project.resolve("src/App.java");

        Path untrackedFile =
                project.resolve("src/NewFile.java");

        Path backupFile =
                project.resolve(
                        ".aiforge-backups/test.bak"
                );

        Files.createDirectories(
                trackedFile.getParent()
        );

        Files.writeString(
                trackedFile,
                "class App { String value = \"before\"; }",
                StandardCharsets.UTF_8
        );

        runGit(
                project,
                "add",
                "."
        );

        runGit(
                project,
                "-c",
                "user.name=AIForge Test",
                "-c",
                "user.email=aiforge-test@localhost",
                "commit",
                "-m",
                "initial"
        );

        Files.writeString(
                trackedFile,
                "class App { String value = \"changed\"; }",
                StandardCharsets.UTF_8
        );

        Files.writeString(
                untrackedFile,
                "class NewFile {}",
                StandardCharsets.UTF_8
        );

        Files.createDirectories(
                backupFile.getParent()
        );

        Files.writeString(
                backupFile,
                "backup",
                StandardCharsets.UTF_8
        );

        GitCheckpointService.Checkpoint checkpoint =
                gitCheckpointService.createCheckpoint(
                        project.toString(),
                        "AIForge test checkpoint"
                );

        assertNotNull(checkpoint);
        assertTrue(
                checkpoint.isCreated(),
                checkpoint.getReason()
        );

        assertNotNull(
                checkpoint.getCheckpointId()
        );

        assertNotNull(
                checkpoint.getCommitHash()
        );

        assertNotNull(
                checkpoint.getCheckpointRef()
        );

        String trackedContent =
                readCheckpointFile(
                        project,
                        checkpoint,
                        "src/App.java"
                );

        String untrackedContent =
                readCheckpointFile(
                        project,
                        checkpoint,
                        "src/NewFile.java"
                );

        assertEquals(
                "class App { String value = \"changed\"; }",
                trackedContent
        );

        assertEquals(
                "class NewFile {}",
                untrackedContent
        );

        assertFalse(
                checkpointContainsFile(
                        project,
                        checkpoint,
                        ".aiforge-backups/test.bak"
                )
        );
    }

    @Test
    void shouldRestoreModifiedTrackedFileFromCheckpoint() throws Exception {

        Path project =
                createGitProject();

        Path trackedFile =
                project.resolve("src/App.java");

        Files.createDirectories(
                trackedFile.getParent()
        );

        Files.writeString(
                trackedFile,
                "class App { String value = \"original\"; }",
                StandardCharsets.UTF_8
        );

        runGit(
                project,
                "add",
                "."
        );

        runGit(
                project,
                "-c",
                "user.name=AIForge Test",
                "-c",
                "user.email=aiforge-test@localhost",
                "commit",
                "-m",
                "initial"
        );

        GitCheckpointService.Checkpoint checkpoint =
                gitCheckpointService.createCheckpoint(
                        project.toString(),
                        "before modification"
                );

        assertTrue(
                checkpoint.isCreated(),
                checkpoint.getReason()
        );

        Files.writeString(
                trackedFile,
                "class App { String value = \"broken\"; }",
                StandardCharsets.UTF_8
        );

        boolean restored =
                gitCheckpointService.restoreFileToCheckpoint(
                        project.toString(),
                        checkpoint,
                        "src/App.java"
                );

        assertTrue(
                restored
        );

        assertEquals(
                "class App { String value = \"original\"; }",
                Files.readString(
                        trackedFile,
                        StandardCharsets.UTF_8
                )
        );
    }

    @Test
    void shouldDeleteFileThatDidNotExistAtCheckpoint() throws Exception {

        Path project =
                createGitProject();

        Path trackedFile =
                project.resolve("src/App.java");

        Path generatedFile =
                project.resolve("src/Generated.java");

        Files.createDirectories(
                trackedFile.getParent()
        );

        Files.writeString(
                trackedFile,
                "class App {}",
                StandardCharsets.UTF_8
        );

        runGit(
                project,
                "add",
                "."
        );

        runGit(
                project,
                "-c",
                "user.name=AIForge Test",
                "-c",
                "user.email=aiforge-test@localhost",
                "commit",
                "-m",
                "initial"
        );

        GitCheckpointService.Checkpoint checkpoint =
                gitCheckpointService.createCheckpoint(
                        project.toString(),
                        "before generated file"
                );

        assertTrue(
                checkpoint.isCreated(),
                checkpoint.getReason()
        );

        Files.writeString(
                generatedFile,
                "class Generated {}",
                StandardCharsets.UTF_8
        );

        assertTrue(
                Files.exists(
                        generatedFile
                )
        );

        boolean restored =
                gitCheckpointService.restoreFileToCheckpoint(
                        project.toString(),
                        checkpoint,
                        "src/Generated.java"
                );

        assertTrue(
                restored
        );

        assertFalse(
                Files.exists(
                        generatedFile
                )
        );
    }

    @Test
    void shouldIdentifyGitProject() throws Exception {

        Path project =
                createGitProject();

        assertTrue(
                gitCheckpointService.isGitProject(
                        project.toString()
                )
        );
    }

    @Test
    void shouldRejectPathOutsideProjectRoot() throws Exception {

        Path project =
                createGitProject();

        Path trackedFile =
                project.resolve("App.java");

        Files.writeString(
                trackedFile,
                "class App {}",
                StandardCharsets.UTF_8
        );

        runGit(
                project,
                "add",
                "."
        );

        runGit(
                project,
                "-c",
                "user.name=AIForge Test",
                "-c",
                "user.email=aiforge-test@localhost",
                "commit",
                "-m",
                "initial"
        );

        GitCheckpointService.Checkpoint checkpoint =
                gitCheckpointService.createCheckpoint(
                        project.toString(),
                        "security test"
                );

        assertTrue(
                checkpoint.isCreated(),
                checkpoint.getReason()
        );

        Path outsideFile =
                tempDirectory
                        .resolveSibling(
                                "outside.txt"
                        );

        Files.writeString(
                outsideFile,
                "must not be touched"
        );

        boolean restored =
                gitCheckpointService.restoreFileToCheckpoint(
                        project.toString(),
                        checkpoint,
                        "../outside.txt"
                );

        assertFalse(
                restored
        );

        assertEquals(
                "must not be touched",
                Files.readString(
                        outsideFile,
                        StandardCharsets.UTF_8
                )
        );
    }

    // =========================================================
    // CREATE TEMPORARY GIT PROJECT
    // =========================================================

    private Path createGitProject() throws Exception {

        Path project =
                Files.createDirectory(
                        tempDirectory.resolve(
                                "git-project-"
                                        + System.nanoTime()
                        )
                );

        runGit(
                project,
                "init"
        );

        return project;
    }

    // =========================================================
    // READ FILE FROM CHECKPOINT
    // =========================================================

    private String readCheckpointFile(
            Path project,
            GitCheckpointService.Checkpoint checkpoint,
            String relativePath
    ) throws Exception {

        Process process =
                new ProcessBuilder(
                        List.of(
                                "git",
                                "show",
                                checkpoint.getCheckpointRef()
                                        + ":"
                                        + relativePath
                        )
                )
                        .directory(
                                project.toFile()
                        )
                        .redirectErrorStream(
                                true
                        )
                        .start();

        String output =
                new String(
                        process.getInputStream()
                                .readAllBytes(),
                        StandardCharsets.UTF_8
                );

        int exitCode =
                process.waitFor();

        assertEquals(
                0,
                exitCode,
                output
        );

        return output;
    }

    // =========================================================
    // CHECK FILE EXISTS IN CHECKPOINT
    // =========================================================

    private boolean checkpointContainsFile(
            Path project,
            GitCheckpointService.Checkpoint checkpoint,
            String relativePath
    ) throws Exception {

        Process process =
                new ProcessBuilder(
                        List.of(
                                "git",
                                "cat-file",
                                "-e",
                                checkpoint.getCheckpointRef()
                                        + ":"
                                        + relativePath
                        )
                )
                        .directory(
                                project.toFile()
                        )
                        .redirectErrorStream(
                                true
                        )
                        .start();

        process.getInputStream()
                .readAllBytes();

        return process.waitFor() == 0;
    }

    // =========================================================
    // RUN GIT COMMAND
    // =========================================================

    private void runGit(
            Path workingDirectory,
            String... arguments
    ) throws Exception {

        List<String> command =
                new java.util.ArrayList<>();

        command.add(
                "git"
        );

        command.addAll(
                List.of(
                        arguments
                )
        );

        Process process =
                new ProcessBuilder(
                        command
                )
                        .directory(
                                workingDirectory.toFile()
                        )
                        .redirectErrorStream(
                                true
                        )
                        .start();

        String output =
                new String(
                        process.getInputStream()
                                .readAllBytes(),
                        StandardCharsets.UTF_8
                );

        int exitCode =
                process.waitFor();

        assertEquals(
                0,
                exitCode,
                output
        );
    }
}