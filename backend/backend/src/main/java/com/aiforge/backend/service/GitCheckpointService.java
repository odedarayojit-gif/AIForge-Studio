package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class GitCheckpointService {

    private static final String AUTHOR_NAME =
            "AIForge Studio";

    private static final String AUTHOR_EMAIL =
            "aiforge@localhost";

    private static final long COMMAND_TIMEOUT_SECONDS =
            120;

    private static final int MAX_PATHS_PER_ADD_COMMAND =
            250;

    public Checkpoint createCheckpoint(
            String projectPath,
            String message
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            return Checkpoint.unavailable(
                    "Project path is empty."
            );
        }

        Path projectRoot;

        try {

            projectRoot =
                    resolveGitRoot(
                            projectPath
                    );

        } catch (Exception ex) {

            return Checkpoint.unavailable(
                    "Project is not a Git repository."
            );
        }

        if (projectRoot == null) {

            return Checkpoint.unavailable(
                    "Project is not a Git repository."
            );
        }

        Path gitDirectory;
        Path temporaryIndex = null;

        try {

            gitDirectory =
                    resolveGitDirectory(
                            projectRoot
                    );

            if (gitDirectory == null) {

                return Checkpoint.unavailable(
                        "Git directory could not be resolved."
                );
            }

            temporaryIndex =
                    gitDirectory.resolve(
                            "aiforge-index-"
                                    + UUID.randomUUID()
                                    + ".tmp"
                    );

            String currentHead =
                    resolveCurrentHead(
                            projectRoot
                    );

            // =====================================================
            // PREPARE TEMPORARY INDEX
            // =====================================================

            if (
                    currentHead != null
                            && !currentHead.isBlank()
            ) {

                GitResult readTreeResult =
                        runGit(
                                projectRoot,
                                temporaryIndex,
                                List.of(
                                        "read-tree",
                                        currentHead
                                )
                        );

                if (!readTreeResult.success()) {

                    return Checkpoint.unavailable(
                            "Could not prepare temporary Git index: "
                                    + readTreeResult.output()
                    );
                }
            }

            // =====================================================
            // DISCOVER TRACKED CHANGES
            // =====================================================

            GitPathResult trackedResult =
                    resolveTrackedChangedFiles(
                            projectRoot,
                            currentHead
                    );

            if (!trackedResult.success()) {

                return Checkpoint.unavailable(
                        "Could not discover tracked Git changes: "
                                + trackedResult.reason()
                );
            }

            List<String> trackedChangedFiles =
                    trackedResult.paths();

            // =====================================================
            // DISCOVER UNTRACKED FILES
            // =====================================================

            GitPathResult untrackedResult =
                    resolveUntrackedFiles(
                            projectRoot
                    );

            if (!untrackedResult.success()) {

                return Checkpoint.unavailable(
                        "Could not discover untracked Git files: "
                                + untrackedResult.reason()
                );
            }

            List<String> untrackedFiles =
                    untrackedResult.paths();

            // =====================================================
            // BUILD CHECKPOINT FILE SET
            // =====================================================

            Set<String> checkpointPaths =
                    new LinkedHashSet<>();

            for (
                    String trackedFile
                    : trackedChangedFiles
            ) {

                if (
                        trackedFile == null
                                || trackedFile.isBlank()
                ) {
                    continue;
                }

                if (
                        shouldExcludeCheckpointPath(
                                trackedFile
                        )
                ) {
                    continue;
                }

                checkpointPaths.add(
                        trackedFile
                );
            }

            int skippedGeneratedFiles = 0;

            for (
                    String untrackedFile
                    : untrackedFiles
            ) {

                if (
                        untrackedFile == null
                                || untrackedFile.isBlank()
                ) {
                    continue;
                }

                if (
                        shouldExcludeUntrackedFile(
                                untrackedFile
                        )
                ) {

                    skippedGeneratedFiles++;

                    System.out.println(
                            "GIT CHECKPOINT SKIPPED GENERATED FILE = "
                                    + untrackedFile
                    );

                    continue;
                }

                checkpointPaths.add(
                        untrackedFile
                );
            }

            System.out.println(
                    "GIT CHECKPOINT TRACKED CHANGED FILES = "
                            + trackedChangedFiles.size()
            );

            System.out.println(
                    "GIT CHECKPOINT UNTRACKED FILES = "
                            + untrackedFiles.size()
            );

            System.out.println(
                    "GIT CHECKPOINT FILES SELECTED = "
                            + checkpointPaths.size()
            );

            System.out.println(
                    "GIT CHECKPOINT GENERATED FILES SKIPPED = "
                            + skippedGeneratedFiles
            );

            // =====================================================
            // STAGE SELECTED FILES INTO TEMPORARY INDEX
            // =====================================================

            List<String> paths =
                    new ArrayList<>(
                            checkpointPaths
                    );

            for (
                    int start = 0;
                    start < paths.size();
                    start += MAX_PATHS_PER_ADD_COMMAND
            ) {

                int end =
                        Math.min(
                                start
                                        + MAX_PATHS_PER_ADD_COMMAND,
                                paths.size()
                        );

                List<String> batch =
                        paths.subList(
                                start,
                                end
                        );

                List<String> addArguments =
                        new ArrayList<>();

                addArguments.add(
                        "add"
                );

                addArguments.add(
                        "--"
                );

                addArguments.addAll(
                        batch
                );

                GitResult addResult =
                        runGit(
                                projectRoot,
                                temporaryIndex,
                                addArguments
                        );

                if (!addResult.success()) {

                    return Checkpoint.unavailable(
                            "Could not stage selected checkpoint files: "
                                    + addResult.output()
                    );
                }

                System.out.println(
                        "GIT CHECKPOINT STAGED BATCH = "
                                + (start + 1)
                                + "-"
                                + end
                                + " / "
                                + paths.size()
                );
            }

            // =====================================================
            // EXCLUDE AI FORGE BACKUPS
            // =====================================================

            Path backupDirectory =
                    projectRoot.resolve(
                            ".aiforge-backups"
                    );

            if (
                    Files.exists(
                            backupDirectory
                    )
            ) {

                GitResult resetBackupResult =
                        runGit(
                                projectRoot,
                                temporaryIndex,
                                List.of(
                                        "reset",
                                        "--quiet",
                                        "--",
                                        ".aiforge-backups"
                                )
                        );

                if (!resetBackupResult.success()) {

                    System.out.println(
                            "GIT CHECKPOINT BACKUP EXCLUSION WARNING = "
                                    + resetBackupResult.output()
                    );
                }
            }

            // =====================================================
            // WRITE TREE
            // =====================================================

            GitResult treeResult =
                    runGit(
                            projectRoot,
                            temporaryIndex,
                            List.of(
                                    "write-tree"
                            )
                    );

            if (!treeResult.success()) {

                return Checkpoint.unavailable(
                        "Could not create Git tree: "
                                + treeResult.output()
                );
            }

            String treeHash =
                    treeResult.output()
                            .trim();

            if (treeHash.isBlank()) {

                return Checkpoint.unavailable(
                        "Git tree hash is empty."
                );
            }

            // =====================================================
            // CREATE CHECKPOINT COMMIT
            // =====================================================

            String checkpointMessage =
                    message == null
                            || message.isBlank()
                            ? "AIForge checkpoint"
                            : message.trim();

            List<String> commitCommand =
                    new ArrayList<>();

            commitCommand.add(
                    "commit-tree"
            );

            commitCommand.add(
                    treeHash
            );

            if (
                    currentHead != null
                            && !currentHead.isBlank()
            ) {

                commitCommand.add(
                        "-p"
                );

                commitCommand.add(
                        currentHead
                );
            }

            commitCommand.add(
                    "-m"
            );

            commitCommand.add(
                    checkpointMessage
            );

            GitResult commitResult =
                    runGitWithEnvironment(
                            projectRoot,
                            temporaryIndex,
                            commitCommand
                    );

            if (!commitResult.success()) {

                return Checkpoint.unavailable(
                        "Could not create Git checkpoint commit: "
                                + commitResult.output()
                );
            }

            String commitHash =
                    commitResult.output()
                            .trim();

            if (commitHash.isBlank()) {

                return Checkpoint.unavailable(
                        "Git checkpoint commit hash is empty."
                );
            }

            // =====================================================
            // PERSIST CHECKPOINT REF
            // =====================================================

            String checkpointId =
                    Instant.now()
                            .toEpochMilli()
                            + "-"
                            + UUID.randomUUID()
                            .toString()
                            .substring(
                                    0,
                                    8
                            );

            String checkpointRef =
                    "refs/aiforge/checkpoints/"
                            + checkpointId;

            GitResult updateRefResult =
                    runGit(
                            projectRoot,
                            temporaryIndex,
                            List.of(
                                    "update-ref",
                                    checkpointRef,
                                    commitHash
                            )
                    );

            if (!updateRefResult.success()) {

                return Checkpoint.unavailable(
                        "Could not persist Git checkpoint reference: "
                                + updateRefResult.output()
                );
            }

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "GIT CHECKPOINT CREATED SUCCESSFULLY"
            );

            System.out.println(
                    "CHECKPOINT ID = "
                            + checkpointId
            );

            System.out.println(
                    "CHECKPOINT COMMIT = "
                            + commitHash
            );

            System.out.println(
                    "CHECKPOINT REF = "
                            + checkpointRef
            );

            System.out.println(
                    "FILES INCLUDED = "
                            + checkpointPaths.size()
            );

            System.out.println(
                    "===================================="
            );

            return Checkpoint.created(
                    checkpointId,
                    commitHash,
                    checkpointRef,
                    checkpointMessage
            );

        } catch (Exception ex) {

            return Checkpoint.unavailable(
                    "Git checkpoint creation failed: "
                            + ex.getMessage()
            );

        } finally {

            if (temporaryIndex != null) {

                try {

                    Files.deleteIfExists(
                            temporaryIndex
                    );

                } catch (Exception ignored) {
                }

                try {

                    Files.deleteIfExists(
                            Paths.get(
                                    temporaryIndex.toString()
                                            + ".lock"
                            )
                    );

                } catch (Exception ignored) {
                }
            }
        }
    }

    // =========================================================
    // DISCOVER TRACKED CHANGED FILES
    // =========================================================

    private GitPathResult resolveTrackedChangedFiles(
            Path projectRoot,
            String currentHead
    ) {

        if (
                currentHead == null
                        || currentHead.isBlank()
        ) {

            return GitPathResult.success(
                    List.of()
            );
        }

        GitResult result =
                runGit(
                        projectRoot,
                        null,
                        List.of(
                                "diff",
                                "--name-only",
                                "--no-renames",
                                "-z",
                                currentHead,
                                "--",
                                "."
                        )
                );

        if (!result.success()) {

            return GitPathResult.failure(
                    result.output()
            );
        }

        return GitPathResult.success(
                parseNullSeparatedPaths(
                        result.output()
                )
        );
    }

    // =========================================================
    // DISCOVER UNTRACKED FILES
    // =========================================================

    private GitPathResult resolveUntrackedFiles(
            Path projectRoot
    ) {

        GitResult result =
                runGit(
                        projectRoot,
                        null,
                        List.of(
                                "ls-files",
                                "--others",
                                "--exclude-standard",
                                "-z",
                                "--",
                                "."
                        )
                );

        if (!result.success()) {

            return GitPathResult.failure(
                    result.output()
            );
        }

        return GitPathResult.success(
                parseNullSeparatedPaths(
                        result.output()
                )
        );
    }

    // =========================================================
    // PARSE NULL-SEPARATED GIT PATHS
    // =========================================================

    private List<String> parseNullSeparatedPaths(
            String output
    ) {

        if (
                output == null
                        || output.isEmpty()
        ) {

            return List.of();
        }

        Set<String> result =
                new LinkedHashSet<>();

        int start = 0;

        for (
                int i = 0;
                i < output.length();
                i++
        ) {

            if (
                    output.charAt(i)
                            != '\0'
            ) {
                continue;
            }

            if (i > start) {

                String rawPath =
                        output.substring(
                                start,
                                i
                        );

                addNormalizedPath(
                        result,
                        rawPath
                );
            }

            start =
                    i + 1;
        }

        if (start < output.length()) {

            addNormalizedPath(
                    result,
                    output.substring(
                            start
                    )
            );
        }

        return new ArrayList<>(
                result
        );
    }

    // =========================================================
    // ADD NORMALIZED PATH
    // =========================================================

    private void addNormalizedPath(
            Set<String> result,
            String rawPath
    ) {

        if (
                rawPath == null
                        || rawPath.isBlank()
        ) {

            return;
        }

        String normalized =
                rawPath
                        .replace(
                                "\\",
                                "/"
                        )
                        .trim();

        if (normalized.isBlank()) {
            return;
        }

        result.add(
                normalized
        );
    }

    // =========================================================
    // EXCLUDE AI FORGE INTERNAL PATHS
    // =========================================================

    private boolean shouldExcludeCheckpointPath(
            String relativePath
    ) {

        if (
                relativePath == null
                        || relativePath.isBlank()
        ) {

            return true;
        }

        String normalized =
                relativePath
                        .replace(
                                "\\",
                                "/"
                        )
                        .trim()
                        .toLowerCase();

        return normalized.equals(
                ".aiforge-backups"
        )
                || normalized.startsWith(
                ".aiforge-backups/"
        )
                || normalized.equals(
                ".git"
        )
                || normalized.startsWith(
                ".git/"
        );
    }

    // =========================================================
    // EXCLUDE GENERATED / TEMPORARY UNTRACKED FILES
    // =========================================================

    private boolean shouldExcludeUntrackedFile(
            String relativePath
    ) {

        if (
                relativePath == null
                        || relativePath.isBlank()
        ) {

            return true;
        }

        String normalized =
                relativePath
                        .replace(
                                "\\",
                                "/"
                        )
                        .trim()
                        .toLowerCase();

        if (
                shouldExcludeCheckpointPath(
                        normalized
                )
        ) {

            return true;
        }

        String[] generatedDirectories = {
                "build/",
                "target/",
                "node_modules/",
                "dist/",
                ".gradle/",
                "out/",
                "bin/",
                ".next/",
                ".nuxt/",
                ".cache/"
        };

        for (
                String generatedDirectory
                : generatedDirectories
        ) {

            if (
                    normalized.startsWith(
                            generatedDirectory
                    )
                            || normalized.contains(
                            "/" + generatedDirectory
                    )
            ) {

                return true;
            }
        }

        if (
                normalized.endsWith(
                        ".bak"
                )
                        || normalized.endsWith(
                        ".class"
                )
                        || normalized.endsWith(
                        ".jar"
                )
                        || normalized.endsWith(
                        ".war"
                )
                        || normalized.endsWith(
                        ".ear"
                )
        ) {

            return true;
        }

        return false;
    }

    // =========================================================
    // RESTORE FILE TO CHECKPOINT
    // =========================================================

    public boolean restoreFileToCheckpoint(
            String projectPath,
            Checkpoint checkpoint,
            String relativeFilePath
    ) {

        if (
                checkpoint == null
                        || !checkpoint.isCreated()
        ) {

            return false;
        }

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            return false;
        }

        Path projectRoot;

        try {

            projectRoot =
                    resolveGitRoot(
                            projectPath
                    );

        } catch (Exception ex) {

            return false;
        }

        if (projectRoot == null) {
            return false;
        }

        String normalizedPath =
                relativeFilePath
                        .replace(
                                "\\",
                                "/"
                        )
                        .trim();

        Path target =
                projectRoot
                        .resolve(
                                normalizedPath
                        )
                        .normalize();

        if (
                !target.startsWith(
                        projectRoot
                )
        ) {

            return false;
        }

        String checkpointRef =
                checkpoint.getCheckpointRef();

        GitResult existsResult =
                runGit(
                        projectRoot,
                        null,
                        List.of(
                                "cat-file",
                                "-e",
                                checkpointRef
                                        + ":"
                                        + normalizedPath
                        )
                );

        try {

            if (existsResult.success()) {

                GitResult contentResult =
                        runGit(
                                projectRoot,
                                null,
                                List.of(
                                        "show",
                                        checkpointRef
                                                + ":"
                                                + normalizedPath
                                )
                        );

                if (!contentResult.success()) {
                    return false;
                }

                if (
                        target.getParent()
                                != null
                ) {

                    Files.createDirectories(
                            target.getParent()
                    );
                }

                Files.writeString(
                        target,
                        contentResult.output(),
                        StandardCharsets.UTF_8
                );

                return true;
            }

            Files.deleteIfExists(
                    target
            );

            return true;

        } catch (Exception ex) {

            return false;
        }
    }

    // =========================================================
    // GIT PROJECT CHECK
    // =========================================================

    public boolean isGitProject(
            String projectPath
    ) {

        try {

            return resolveGitRoot(
                    projectPath
            ) != null;

        } catch (Exception ex) {

            return false;
        }
    }

    // =========================================================
    // RESOLVE GIT ROOT
    // =========================================================

    private Path resolveGitRoot(
            String projectPath
    ) throws Exception {

        Path suppliedRoot =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        GitResult result =
                runGit(
                        suppliedRoot,
                        null,
                        List.of(
                                "rev-parse",
                                "--show-toplevel"
                        )
                );

        if (!result.success()) {
            return null;
        }

        String output =
                result.output()
                        .trim();

        if (output.isBlank()) {
            return null;
        }

        return Paths.get(
                        output
                )
                .toAbsolutePath()
                .normalize();
    }

    // =========================================================
    // RESOLVE GIT DIRECTORY
    // =========================================================

    private Path resolveGitDirectory(
            Path projectRoot
    ) throws Exception {

        GitResult result =
                runGit(
                        projectRoot,
                        null,
                        List.of(
                                "rev-parse",
                                "--path-format=absolute",
                                "--git-dir"
                        )
                );

        if (!result.success()) {
            return null;
        }

        String output =
                result.output()
                        .trim();

        if (output.isBlank()) {
            return null;
        }

        return Paths.get(
                        output
                )
                .toAbsolutePath()
                .normalize();
    }

    // =========================================================
    // RESOLVE CURRENT HEAD
    // =========================================================

    private String resolveCurrentHead(
            Path projectRoot
    ) {

        GitResult result =
                runGit(
                        projectRoot,
                        null,
                        List.of(
                                "rev-parse",
                                "--verify",
                                "HEAD"
                        )
                );

        if (!result.success()) {
            return null;
        }

        String head =
                result.output()
                        .trim();

        return head.isBlank()
                ? null
                : head;
    }

    // =========================================================
    // RUN GIT
    // =========================================================

    private GitResult runGit(
            Path workingDirectory,
            Path temporaryIndex,
            List<String> arguments
    ) {

        return runGitWithEnvironment(
                workingDirectory,
                temporaryIndex,
                arguments
        );
    }

    // =========================================================
    // RUN GIT WITH ENVIRONMENT
    // =========================================================

    private GitResult runGitWithEnvironment(
            Path workingDirectory,
            Path temporaryIndex,
            List<String> arguments
    ) {

        Process process = null;
        Thread outputReader = null;

        StringBuilder output =
                new StringBuilder();

        try {

            List<String> command =
                    new ArrayList<>();

            command.add(
                    "git"
            );

            command.addAll(
                    arguments
            );

            ProcessBuilder builder =
                    new ProcessBuilder(
                            command
                    );

            builder.directory(
                    workingDirectory.toFile()
            );

            builder.redirectErrorStream(
                    true
            );

            if (temporaryIndex != null) {

                builder.environment()
                        .put(
                                "GIT_INDEX_FILE",
                                temporaryIndex
                                        .toAbsolutePath()
                                        .toString()
                        );
            }

            builder.environment()
                    .put(
                            "GIT_AUTHOR_NAME",
                            AUTHOR_NAME
                    );

            builder.environment()
                    .put(
                            "GIT_AUTHOR_EMAIL",
                            AUTHOR_EMAIL
                    );

            builder.environment()
                    .put(
                            "GIT_COMMITTER_NAME",
                            AUTHOR_NAME
                    );

            builder.environment()
                    .put(
                            "GIT_COMMITTER_EMAIL",
                            AUTHOR_EMAIL
                    );

            process =
                    builder.start();

            // =====================================================
            // DRAIN PROCESS OUTPUT WHILE GIT IS RUNNING
            // =====================================================

            Process activeProcess =
                    process;

            outputReader =
                    new Thread(
                            () -> {
                                try (
                                        InputStream input =
                                                activeProcess
                                                        .getInputStream()
                                ) {

                                    output.append(
                                            new String(
                                                    input.readAllBytes(),
                                                    StandardCharsets.UTF_8
                                            )
                                    );

                                } catch (Exception readerError) {

                                    synchronized (output) {

                                        if (
                                                output.length() > 0
                                        ) {

                                            output.append(
                                                    "\n"
                                            );
                                        }

                                        output.append(
                                                "Git output reader error: "
                                                        + (
                                                        readerError.getMessage()
                                                                == null
                                                                ? "unknown"
                                                                : readerError.getMessage()
                                                )
                                        );
                                    }
                                }
                            },
                            "aiforge-git-output-reader"
                    );

            outputReader.setDaemon(
                    true
            );

            outputReader.start();

            boolean completed =
                    process.waitFor(
                            COMMAND_TIMEOUT_SECONDS,
                            TimeUnit.SECONDS
                    );

            if (!completed) {

                process.destroy();

                try {

                    if (
                            !process.waitFor(
                                    2,
                                    TimeUnit.SECONDS
                            )
                    ) {

                        process.destroyForcibly();
                    }

                } catch (InterruptedException interruptedException) {

                    Thread.currentThread()
                            .interrupt();

                    process.destroyForcibly();
                }

                if (outputReader != null) {

                    try {

                        outputReader.join(
                                2000
                        );

                    } catch (InterruptedException interruptedException) {

                        Thread.currentThread()
                                .interrupt();
                    }
                }

                return new GitResult(
                        false,
                        "Git command timed out."
                                + (
                                output.length() > 0
                                        ? "\n"
                                        + output
                                        : ""
                        )
                );
            }

            if (outputReader != null) {

                try {

                    outputReader.join(
                            2000
                    );

                } catch (InterruptedException interruptedException) {

                    Thread.currentThread()
                            .interrupt();
                }
            }

            return new GitResult(
                    process.exitValue() == 0,
                    output.toString()
            );

        } catch (IOException ex) {

            if (process != null) {

                try {

                    process.destroyForcibly();

                } catch (Exception ignored) {
                }
            }

            return new GitResult(
                    false,
                    ex.getMessage() == null
                            ? "Git command failed."
                            : ex.getMessage()
            );

        } catch (InterruptedException ex) {

            Thread.currentThread()
                    .interrupt();

            if (process != null) {

                try {

                    process.destroyForcibly();

                } catch (Exception ignored) {
                }
            }

            return new GitResult(
                    false,
                    "Git command was interrupted."
            );

        } catch (Exception ex) {

            if (process != null) {

                try {

                    process.destroyForcibly();

                } catch (Exception ignored) {
                }
            }

            return new GitResult(
                    false,
                    ex.getMessage() == null
                            ? "Git command failed."
                            : ex.getMessage()
            );
        }
    }

    // =========================================================
    // GIT RESULT
    // =========================================================

    private record GitResult(
            boolean success,
            String output
    ) {
    }

    // =========================================================
    // GIT PATH RESULT
    // =========================================================

    private record GitPathResult(
            boolean success,
            List<String> paths,
            String reason
    ) {

        static GitPathResult success(
                List<String> paths
        ) {

            return new GitPathResult(
                    true,
                    paths == null
                            ? List.of()
                            : paths,
                    null
            );
        }

        static GitPathResult failure(
                String reason
        ) {

            return new GitPathResult(
                    false,
                    List.of(),
                    reason == null
                            || reason.isBlank()
                            ? "Git path discovery failed."
                            : reason
            );
        }
    }

    // =========================================================
    // CHECKPOINT MODEL
    // =========================================================

    public static class Checkpoint {

        private final boolean created;
        private final String checkpointId;
        private final String commitHash;
        private final String checkpointRef;
        private final String message;
        private final String reason;

        private Checkpoint(
                boolean created,
                String checkpointId,
                String commitHash,
                String checkpointRef,
                String message,
                String reason
        ) {

            this.created =
                    created;

            this.checkpointId =
                    checkpointId;

            this.commitHash =
                    commitHash;

            this.checkpointRef =
                    checkpointRef;

            this.message =
                    message;

            this.reason =
                    reason;
        }

        public static Checkpoint created(
                String checkpointId,
                String commitHash,
                String checkpointRef,
                String message
        ) {

            return new Checkpoint(
                    true,
                    checkpointId,
                    commitHash,
                    checkpointRef,
                    message,
                    null
            );
        }

        public static Checkpoint unavailable(
                String reason
        ) {

            return new Checkpoint(
                    false,
                    null,
                    null,
                    null,
                    null,
                    reason
            );
        }

        public boolean isCreated() {
            return created;
        }

        public String getCheckpointId() {
            return checkpointId;
        }

        public String getCommitHash() {
            return commitHash;
        }

        public String getCheckpointRef() {
            return checkpointRef;
        }

        public String getMessage() {
            return message;
        }

        public String getReason() {
            return reason;
        }
    }
}