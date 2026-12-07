package com.aiforge.backend.service;

import com.aiforge.backend.entity.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class ProjectFileEditService {

    private final SecretProtectionService secretProtectionService;
    private final GuardedProjectFileWriterService guardedFileWriterService;


    @Autowired
    public ProjectFileEditService(
            SecretProtectionService secretProtectionService,
            GuardedProjectFileWriterService guardedFileWriterService
    ) {
        this.secretProtectionService = secretProtectionService;
        this.guardedFileWriterService = guardedFileWriterService;
    }

    public ProjectFileEditService(
            SecretProtectionService secretProtectionService
    ) {
        this(secretProtectionService, null);
    }

// =========================================================
// GUARDED SAFE FILE UPDATE (STAGE 5B.2A)
// =========================================================

    public EditResult updateFile(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String newContent
    ) {
        return updateFile(user, projectId, projectPath, relativeFilePath, newContent, null);
    }

    public EditResult updateFile(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String newContent,
            String expectedCurrentHash
    ) {
        if (guardedFileWriterService == null) {
            throw new IllegalStateException("GuardedProjectFileWriterService is required for guarded interactive write");
        }
        Objects.requireNonNull(user, "User must not be null");
        Objects.requireNonNull(projectId, "Project ID must not be null");

        GuardedProjectFileWriterService.FileWriteItem item =
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveGuardedUpdate(
                        relativeFilePath,
                        newContent,
                        expectedCurrentHash
                );

        GuardedProjectFileWriterService.SingleWriteRequest writeRequest =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        user,
                        projectId,
                        null,
                        null,
                        item
                );

        PhysicalFileWriteTransactionExecutor.WriteResultItem result =
                guardedFileWriterService.executeWrite(writeRequest);

        return new EditResult(
                relativeFilePath,
                result.backupId(),
                result.contentHash()
        );
    }

// =========================================================
// GUARDED SAFE BACKUP RESTORE (STAGE 5B.2B & 5B.2C)
// =========================================================

    public EditResult restoreBackup(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String backupId,
            String expectedCurrentHash
    ) {
        if (guardedFileWriterService == null) {
            throw new IllegalStateException("GuardedProjectFileWriterService is required for guarded interactive rollback");
        }
        Objects.requireNonNull(user, "User must not be null");
        Objects.requireNonNull(projectId, "Project ID must not be null");
        if (backupId == null || backupId.isBlank()) {
            throw new IllegalArgumentException("Backup ID cannot be empty.");
        }
        if (expectedCurrentHash == null || expectedCurrentHash.isBlank()) {
            throw new IllegalArgumentException("expectedCurrentHash must not be null or blank for guarded restore");
        }

        GuardedProjectFileWriterService.FileWriteItem item =
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveRestoreBackup(
                        relativeFilePath,
                        backupId,
                        expectedCurrentHash
                );

        GuardedProjectFileWriterService.SingleWriteRequest writeRequest =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        user,
                        projectId,
                        null,
                        null,
                        item
                );

        PhysicalFileWriteTransactionExecutor.WriteResultItem result =
                guardedFileWriterService.executeWrite(writeRequest);

        return new EditResult(
                relativeFilePath,
                result.backupId(),
                result.contentHash()
        );
    }

    public EditResult restoreBackup(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String backupId
    ) {
        throw new IllegalArgumentException("expectedCurrentHash is required for contextual guarded rollback");
    }

    public EditResult createFile(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String initialContent
    ) {
        if (guardedFileWriterService == null || user == null || projectId == null) {
            return createFile(projectPath, relativeFilePath, initialContent);
        }

        GuardedProjectFileWriterService.FileWriteItem item =
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveCreate(
                        relativeFilePath,
                        initialContent
                );

        GuardedProjectFileWriterService.SingleWriteRequest writeRequest =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        user,
                        projectId,
                        null,
                        null,
                        item
                );

        PhysicalFileWriteTransactionExecutor.WriteResultItem resultItem =
                guardedFileWriterService.executeWrite(writeRequest);

        return new EditResult(
                resultItem.canonicalPath(),
                null,
                true,
                resultItem.contentHash()
        );
    }

    public void deleteCreatedFile(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath
    ) {
        if (guardedFileWriterService == null || user == null || projectId == null) {
            deleteCreatedFile(projectPath, relativeFilePath);
            return;
        }

        GuardedProjectFileWriterService.FileWriteItem item =
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveDelete(
                        relativeFilePath
                );

        GuardedProjectFileWriterService.SingleWriteRequest writeRequest =
                new GuardedProjectFileWriterService.SingleWriteRequest(
                        user,
                        projectId,
                        null,
                        null,
                        item
                );

        guardedFileWriterService.executeWrite(writeRequest);
    }

// =========================================================
// SAFE FILE UPDATE
// =========================================================

    public EditResult updateFile(
            String projectPath,
            String relativeFilePath,
            String newContent
    ) {

        Path root =
                normalizeProjectPath(
                        projectPath
                );


        // =====================================================
        // VALIDATE INPUT BEFORE Path.resolve()
        // =====================================================

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Target file path cannot be empty."
            );
        }


        if (
                relativeFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid target file path."
            );
        }


        if (newContent == null) {

            throw new IllegalArgumentException(
                    "New file content cannot be null."
            );
        }


        // =====================================================
        // RESOLVE TARGET
        // =====================================================

        Path targetFile =
                root
                        .resolve(
                                relativeFilePath
                        )
                        .normalize();


        /*
         * ../../ ke through project ke bahar
         * file edit nahi hone dena.
         */
        if (!targetFile.startsWith(root)) {

            throw new SecurityException(
                    "File edit outside project root is blocked."
            );
        }


        if (
                isInsideBlockedDirectory(
                        root,
                        targetFile
                )
        ) {

            throw new SecurityException(
                    "Modification inside generated or protected directory is blocked."
            );
        }


        if (!Files.exists(targetFile)) {

            throw new RuntimeException(
                    "File does not exist: "
                            + relativeFilePath
            );
        }


        if (!Files.isRegularFile(targetFile)) {

            throw new RuntimeException(
                    "Target is not a regular file."
            );
        }


        // =====================================================
        // REAL PATH / SYMLINK CHECK
        // =====================================================

        try {

            targetFile =
                    targetFile.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve real target file path.",
                    e
            );
        }


        if (!targetFile.startsWith(root)) {

            throw new SecurityException(
                    "Symlink escape outside project root is blocked."
            );
        }


        /*
         * Real path ke baad bhi blocked directory
         * protection.
         */
        if (
                isInsideBlockedDirectory(
                        root,
                        targetFile
                )
        ) {

            throw new SecurityException(
                    "Modification inside generated or protected directory is blocked."
            );
        }


        // =====================================================
        // SECRET FILE PROTECTION
        // =====================================================

        if (
                !secretProtectionService
                        .isFileAllowed(
                                targetFile
                        )
        ) {

            throw new SecurityException(
                    "Sensitive file modification is blocked."
            );
        }


        // =====================================================
        // EDITABLE EXTENSION
        // =====================================================

        if (!hasEditableExtension(targetFile)) {

            throw new SecurityException(
                    "This file type cannot be edited by Code Agent."
            );
        }

        Path backupFile = null;

        try {

            // =================================================
            // STEP 1 - READ ORIGINAL CONTENT
            // =================================================

            String originalContent =
                    Files.readString(
                            targetFile,
                            StandardCharsets.UTF_8
                    );


            /*
             * AI ko redacted placeholders mile
             * Original secrets write se pehle safely
             * restore honge.
             */
            String safeNewContent =
                    secretProtectionService
                            .restoreSecrets(
                                    originalContent,
                                    newContent
                            );


            // =================================================
            // STEP 2 - CREATE BACKUP
            // =================================================

            backupFile =
                    createBackup(
                            root,
                            targetFile
                    );


            Files.copy(
                    targetFile,
                    backupFile,
                    StandardCopyOption.REPLACE_EXISTING
            );


            System.out.println(
                    "BACKUP CREATED = "
                            + backupFile
                            .getFileName()
                            .toString()
            );


            // =================================================
            // STEP 3 - WRITE NEW CONTENT
            // =================================================

            Files.writeString(
                    targetFile,
                    safeNewContent,
                    StandardCharsets.UTF_8
            );


            System.out.println(
                    "CODE AGENT FILE UPDATED = "
                            + relativeFilePath
            );


            return new EditResult(
                    relativeFilePath,
                    backupFile
                            .getFileName()
                            .toString()
            );


        } catch (IOException e) {

            /*
             * Backup ban chuka ho aur write fail ho jaye,
             * to current file ko immediately original state
             * me restore karo.
             */
            if (
                    backupFile != null
                            && Files.exists(backupFile)
            ) {

                try {

                    Files.copy(
                            backupFile,
                            targetFile,
                            StandardCopyOption.REPLACE_EXISTING
                    );

                    System.out.println(
                            "SELF ROLLBACK SUCCESS = "
                                    + relativeFilePath
                    );

                } catch (IOException rollbackError) {

                    System.out.println(
                            "SELF ROLLBACK FAILED = "
                                    + relativeFilePath
                                    + " | "
                                    + rollbackError.getMessage()
                    );

                    throw new RuntimeException(
                            "Failed to update file and self-rollback also failed: "
                                    + relativeFilePath,
                            rollbackError
                    );
                }
            }

            throw new RuntimeException(
                    "Failed to update file: "
                            + relativeFilePath,
                    e
            );
        }
    }

    public EditResult createFile(
            String projectPath,
            String relativeFilePath,
            String newContent
    ) {

        Path root =
                normalizeProjectPath(
                        projectPath
                );

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Target file path cannot be empty."
            );
        }

        if (
                relativeFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid target file path."
            );
        }

        if (newContent == null) {

            throw new IllegalArgumentException(
                    "New file content cannot be null."
            );
        }

        Path targetFile =
                root
                        .resolve(
                                relativeFilePath
                        )
                        .normalize();

        if (!targetFile.startsWith(root)) {

            throw new SecurityException(
                    "File creation outside project root is blocked."
            );
        }

        if (
                isInsideBlockedDirectory(
                        root,
                        targetFile
                )
        ) {

            throw new SecurityException(
                    "Creation inside generated or protected directory is blocked."
            );
        }

        /*
         * New-file creation must never overwrite
         * an existing file.
         */
        if (Files.exists(targetFile)) {

            throw new RuntimeException(
                    "File already exists: "
                            + relativeFilePath
            );
        }

        if (!hasEditableExtension(targetFile)) {

            throw new SecurityException(
                    "This file type cannot be created by Code Agent."
            );
        }

        /*
         * Create parent directories only after all
         * basic target-path checks have passed.
         */
        Path parentDirectory =
                targetFile.getParent();

        if (parentDirectory == null) {

            throw new SecurityException(
                    "Invalid target file location."
            );
        }

        try {

            Files.createDirectories(
                    parentDirectory
            );

            Path realParentDirectory =
                    parentDirectory.toRealPath();

            if (
                    !realParentDirectory.startsWith(
                            root
                    )
            ) {

                throw new SecurityException(
                        "Parent directory outside project root is blocked."
                );
            }

            if (
                    isInsideBlockedDirectory(
                            root,
                            realParentDirectory
                    )
            ) {

                throw new SecurityException(
                        "Creation inside generated or protected directory is blocked."
                );
            }

            /*
             * Secret protection still applies to
             * newly-created files.
             */
            if (
                    !secretProtectionService
                            .isFileAllowed(
                                    realParentDirectory
                                            .resolve(
                                                    targetFile
                                                            .getFileName()
                                            )
                            )
            ) {

                throw new SecurityException(
                        "Sensitive file creation is blocked."
                );
            }

            /*
             * Re-check because the file could have been
             * created between the first existence check
             * and this point.
             */
            if (Files.exists(targetFile)) {

                throw new RuntimeException(
                        "File already exists: "
                                + relativeFilePath
                );
            }

            Files.writeString(
                    targetFile,
                    newContent,
                    StandardCharsets.UTF_8
            );

            System.out.println(
                    "CODE AGENT FILE CREATED = "
                            + relativeFilePath
            );

            return new EditResult(
                    relativeFilePath,
                    null,
                    true
            );

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to create file: "
                            + relativeFilePath,
                    e
            );
        }
    }

// =========================================================
// RESTORE BACKUP
// =========================================================

    public void restoreBackup(
            String projectPath,
            String relativeFilePath,
            String backupId
    ) {

        Path root =
                normalizeProjectPath(
                        projectPath
                );


        // =====================================================
        // VALIDATE BACKUP ID BEFORE USING IT AS A PATH
        // =====================================================

        if (
                backupId == null
                        || backupId.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Backup ID cannot be empty."
            );
        }


        /*
         * Backup ID must only be a filename.
         *
         * These are blocked:
         *
         * ../backup.bak
         * folder/backup.bak
         * folder\backup.bak
         */
        if (
                backupId.contains("/")
                        || backupId.contains("\\")
                        || backupId.contains("..")
        ) {

            throw new SecurityException(
                    "Invalid backup ID."
            );
        }


        /*
         * Only AIForge backup files are accepted.
         */
        if (!backupId.endsWith(".bak")) {

            throw new SecurityException(
                    "Invalid backup ID."
            );
        }


        /*
         * Prevent oversized filenames and
         * newline/tab/control-character injection.
         *
         * IMPORTANT:
         * This check must happen BEFORE Path.resolve().
         */
        if (
                backupId.length() > 255
                        || backupId
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid backup ID."
            );
        }

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Target file path cannot be empty."
            );
        }
        if (
                relativeFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid target file path."
            );
        }

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Target file path cannot be empty."
            );
        }


        if (
                relativeFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid target file path."
            );
        }

        // =====================================================
        // RESOLVE TARGET FILE
        // =====================================================

        Path targetFile =
                root
                        .resolve(
                                relativeFilePath
                        )
                        .normalize();


        /*
         * Prevent target path traversal.
         */
        if (!targetFile.startsWith(root)) {

            throw new SecurityException(
                    "Target file outside project root is blocked."
            );
        }


        // =====================================================
        // RESOLVE ALLOWED BACKUP DIRECTORY
        // =====================================================

        Path allowedBackupRoot =
                root
                        .resolve(
                                ".aiforge-backups"
                        )
                        .toAbsolutePath()
                        .normalize();


        if (!Files.exists(allowedBackupRoot)) {

            throw new RuntimeException(
                    "Backup directory does not exist."
            );
        }


        Path realBackupRoot;

        try {

            realBackupRoot =
                    allowedBackupRoot
                            .toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve backup directory.",
                    e
            );
        }


        /*
         * .aiforge-backups itself cannot be
         * a symlink escaping outside the project.
         */
        if (!realBackupRoot.startsWith(root)) {

            throw new SecurityException(
                    "Backup directory outside project root is blocked."
            );
        }


        // =====================================================
        // RESOLVE BACKUP FILE
        // =====================================================

        Path backupFile =
                allowedBackupRoot
                        .resolve(
                                backupId
                        )
                        .normalize();


        /*
         * Defense-in-depth.
         */
        if (!backupFile.startsWith(allowedBackupRoot)) {

            throw new SecurityException(
                    "Backup file outside allowed backup directory is blocked."
            );
        }


        // =====================================================
        // VALIDATE TARGET FILE
        // =====================================================

        if (!Files.exists(targetFile)) {

            throw new RuntimeException(
                    "Target file does not exist: "
                            + relativeFilePath
            );
        }


        if (!Files.isRegularFile(targetFile)) {

            throw new RuntimeException(
                    "Target is not a regular file: "
                            + relativeFilePath
            );
        }


        Path realTargetFile;

        try {

            realTargetFile =
                    targetFile
                            .toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve target file.",
                    e
            );
        }


        /*
         * Prevent symlink target escaping
         * outside project root.
         */
        if (!realTargetFile.startsWith(root)) {

            throw new SecurityException(
                    "Symlink target outside project root is blocked."
            );
        }


        // =====================================================
        // VALIDATE BACKUP FILE
        // =====================================================

        if (!Files.exists(backupFile)) {

            throw new RuntimeException(
                    "Backup file does not exist."
            );
        }


        Path realBackupFile;

        try {

            realBackupFile =
                    backupFile
                            .toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve backup file.",
                    e
            );
        }


        /*
         * Backup file itself could be a symlink.
         * It must still resolve inside the real
         * .aiforge-backups directory.
         */
        if (!realBackupFile.startsWith(realBackupRoot)) {

            throw new SecurityException(
                    "Backup symlink outside allowed backup directory is blocked."
            );
        }


        if (!Files.isRegularFile(realBackupFile)) {

            throw new SecurityException(
                    "Backup is not a regular file."
            );
        }


        String backupFileName =
                realBackupFile
                        .getFileName()
                        .toString();


        /*
         * Defense-in-depth:
         * backup file must still end with .bak.
         */
        if (!backupFileName.endsWith(".bak")) {

            throw new SecurityException(
                    "Invalid backup file extension."
            );
        }


        // =====================================================
        // BIND BACKUP TO TARGET FILE
        // =====================================================

        String targetRelativeName =
                root
                        .relativize(
                                realTargetFile
                        )
                        .toString()
                        .replace(
                                "\\",
                                "__"
                        )
                        .replace(
                                "/",
                                "__"
                        );


        String expectedBackupSuffix =
                "__"
                        + targetRelativeName
                        + ".bak";


        /*
         * Example:
         *
         * Target:
         * frontend/src/App.jsx
         *
         * Backup:
         * 20260906-193000-123__
         * frontend__src__App.jsx.bak
         *
         * A backup belonging to another file
         * cannot overwrite this target.
         */
        if (
                !backupFileName.endsWith(
                        expectedBackupSuffix
                )
        ) {

            throw new SecurityException(
                    "Backup does not belong to the requested target file."
            );
        }


        // =====================================================
        // RESTORE
        // =====================================================

        Path restoreTempFile = null;

        try {

            restoreTempFile =
                    Files.createTempFile(
                            realTargetFile.getParent(),
                            realTargetFile.getFileName().toString(),
                            ".aiforge-restore.tmp"
                    );


            /*
             * Backup ko pehle temporary file me
             * completely write karo.
             */
            Files.copy(
                    realBackupFile,
                    restoreTempFile,
                    StandardCopyOption.REPLACE_EXISTING
            );


            /*
             * Same filesystem par temporary file ko
             * target par replace karo.
             *
             * ATOMIC_MOVE supported ho to use karo.
             * Kuch filesystems/Windows environments me
             * ATOMIC_MOVE unsupported ho sakta hai, isliye
             * safe fallback rakha gaya hai.
             */
            try {

                Files.move(
                        restoreTempFile,
                        realTargetFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                );

                restoreTempFile = null;

            } catch (java.nio.file.AtomicMoveNotSupportedException e) {

                Files.move(
                        restoreTempFile,
                        realTargetFile,
                        StandardCopyOption.REPLACE_EXISTING
                );

                restoreTempFile = null;
            }

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to restore backup.",
                    e
            );

        } finally {

            if (restoreTempFile != null) {

                try {

                    Files.deleteIfExists(
                            restoreTempFile
                    );

                } catch (IOException cleanupError) {

                    System.out.println(
                            "RESTORE TEMP CLEANUP FAILED = "
                                    + cleanupError.getMessage()
                    );
                }
            }
        }


        /*
         * Do not log absolute server filesystem paths.
         */
        System.out.println(
                "CODE AGENT FILE RESTORED = "
                        + relativeFilePath
        );
    }

    public void deleteCreatedFile(
            String projectPath,
            String relativeFilePath
    ) {

        Path root =
                normalizeProjectPath(
                        projectPath
                );

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Target file path cannot be empty."
            );
        }

        if (
                relativeFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid target file path."
            );
        }

        Path targetFile =
                root
                        .resolve(
                                relativeFilePath
                        )
                        .normalize();

        if (!targetFile.startsWith(root)) {

            throw new SecurityException(
                    "File deletion outside project root is blocked."
            );
        }

        if (
                isInsideBlockedDirectory(
                        root,
                        targetFile
                )
        ) {

            throw new SecurityException(
                    "Deletion inside generated or protected directory is blocked."
            );
        }

        if (!Files.exists(targetFile)) {

            return;
        }

        if (!Files.isRegularFile(targetFile)) {

            throw new RuntimeException(
                    "Target is not a regular file: "
                            + relativeFilePath
            );
        }

        Path realTargetFile;

        try {

            realTargetFile =
                    targetFile.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve target file.",
                    e
            );
        }

        if (!realTargetFile.startsWith(root)) {

            throw new SecurityException(
                    "Symlink target outside project root is blocked."
            );
        }

        if (
                isInsideBlockedDirectory(
                        root,
                        realTargetFile
                )
        ) {

            throw new SecurityException(
                    "Deletion inside generated or protected directory is blocked."
            );
        }

        if (
                !secretProtectionService
                        .isFileAllowed(
                                realTargetFile
                        )
        ) {

            throw new SecurityException(
                    "Sensitive file deletion is blocked."
            );
        }

        try {

            Files.deleteIfExists(
                    realTargetFile
            );

            System.out.println(
                    "CODE AGENT CREATED FILE DELETED = "
                            + relativeFilePath
            );

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to delete created file: "
                            + relativeFilePath,
                    e
            );
        }
    }

    // =========================================================
    // CREATE BACKUP PATH
    // =========================================================

    private Path createBackup(
            Path projectRoot,
            Path targetFile
    ) throws IOException {

        Path backupRoot =
                projectRoot.resolve(
                        ".aiforge-backups"
                );


        Files.createDirectories(
                backupRoot
        );

        Path realBackupRoot;

        try {

            realBackupRoot =
                    backupRoot.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve real backup directory.",
                    e
            );
        }
        if (!realBackupRoot.startsWith(projectRoot)) {
            throw new SecurityException(
                    "Backup directory symlink escape is blocked."
            );
        }

        String timestamp =
                LocalDateTime
                        .now()
                        .format(
                                DateTimeFormatter.ofPattern(
                                        "yyyyMMdd-HHmmss-SSS"
                                )
                        );


        String relativeName =
                projectRoot
                        .relativize(
                                targetFile
                        )
                        .toString()
                        .replace("\\", "__")
                        .replace("/", "__");


        String uniqueId =
                UUID.randomUUID()
                        .toString()
                        .replace("-", "");

        String backupName =
                timestamp
                        + "-"
                        + uniqueId
                        + "__"
                        + relativeName
                        + ".bak";

        cleanupOldBackups(
                realBackupRoot,
                relativeName
        );

        return realBackupRoot.resolve(
                backupName
        );
    }

    private void cleanupOldBackups(
            Path backupRoot,
            String targetRelativeName
    ) {

        final int maxBackups = 20;

        String backupSuffix =
                "__"
                        + targetRelativeName
                        + ".bak";

        try (
                var stream =
                        Files.list(
                                backupRoot
                        )
        ) {

            var backups =
                    stream
                            .filter(
                                    Files::isRegularFile
                            )
                            .filter(
                                    path ->
                                            path
                                                    .getFileName()
                                                    .toString()
                                                    .endsWith(
                                                            backupSuffix
                                                    )
                            )
                            .sorted(
                                    (a, b) -> {

                                        try {

                                            return Files
                                                    .getLastModifiedTime(a)
                                                    .compareTo(
                                                            Files.getLastModifiedTime(b)
                                                    );

                                        } catch (IOException e) {

                                            return 0;
                                        }
                                    }
                            )
                            .toList();


            int filesToDelete =
                    backups.size()
                            - maxBackups
                            + 1;


            for (
                    int i = 0;
                    i < filesToDelete;
                    i++
            ) {

                Files.deleteIfExists(
                        backups.get(i)
                );
            }

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to clean old backup files.",
                    e
            );
        }
    }

    // =========================================================
    // PROJECT ROOT
    // =========================================================

    private Path normalizeProjectPath(
            String projectPath
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Project path is required."
            );
        }


        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();


        if (!Files.exists(root)) {

            throw new RuntimeException(
                    "Project directory does not exist."
            );
        }


        if (!Files.isDirectory(root)) {

            throw new RuntimeException(
                    "Project path is not a directory."
            );
        }
        try {

            return root.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve real project path.",
                    e
            );
        }
    }

    private boolean isInsideBlockedDirectory(
            Path root,
            Path targetFile
    ) {

        Path relative =
                root.relativize(targetFile);

        for (Path part : relative) {

            if (BLOCKED_DIRECTORIES.contains(
                    part.toString().toLowerCase()
            )) {
                return true;
            }
        }

        return false;
    }

    // =========================================================
    // EXTENSION CHECK
    // =========================================================

    private boolean hasEditableExtension(Path path) {
        return PhysicalFileWriteTransactionExecutor.hasEditableExtension(path);
    }

    private static final Set<String> BLOCKED_DIRECTORIES =
            Set.of(
                    ".git",
                    ".idea",
                    ".vscode",
                    "node_modules",
                    "target",
                    "build",
                    "dist",
                    "out",
                    ".next",
                    "coverage",
                    ".aiforge-backups"
            );

    // =========================================================
    // RESULT
    // =========================================================
    public static class EditResult {

        private final String filePath;
        private final String backupId;
        private final boolean createdFile;
        private final String appliedContentHash;

        public EditResult(
                String filePath,
                String backupId
        ) {
            this(
                    filePath,
                    backupId,
                    false,
                    null
            );
        }

        public EditResult(
                String filePath,
                String backupId,
                boolean createdFile
        ) {
            this(
                    filePath,
                    backupId,
                    createdFile,
                    null
            );
        }

        public EditResult(
                String filePath,
                String backupId,
                String appliedContentHash
        ) {
            this(
                    filePath,
                    backupId,
                    false,
                    appliedContentHash
            );
        }

        public EditResult(
                String filePath,
                String backupId,
                boolean createdFile,
                String appliedContentHash
        ) {
            this.filePath =
                    filePath;
            this.backupId =
                    backupId;
            this.createdFile =
                    createdFile;
            this.appliedContentHash =
                    appliedContentHash;
        }

        public String getFilePath() {
            return filePath;
        }

        public String getBackupId() {
            return backupId;
        }

        public boolean isCreatedFile() {
            return createdFile;
        }

        public String getAppliedContentHash() {
            return appliedContentHash;
        }
    }
}