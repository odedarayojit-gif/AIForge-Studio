package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import com.aiforge.backend.repository.ProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Production Physical File Write Transaction Executor.
 *
 * Runs strictly inside an isolated PostgreSQL transaction (REQUIRES_NEW, timeout = 5s).
 *
 * Responsibilities:
 * 1. Never acquires OS sidecar locks (delegated to non-transactional GuardedProjectFileWriterService).
 * 2. Enforces PostgreSQL lock_timeout (3000ms) before touching any database row locks.
 * 3. Enforces database clock_timestamp() and fails closed if unavailable.
 * 4. Validates project ownership against authenticated user.
 * 5. Autonomous writes:
 *    - Locks AgentTask first via findByTaskIdAndUser_IdAndProject_IdForUpdate().
 *    - Validates task status is strictly "running", user/project/worker match, and lease expiry.
 *    - Locks ProjectFileLease rows in ascending canonical path order.
 *    - Validates each lease is HELD, matches taskId/workerId, matches exact fencing token, and unexpired.
 *    - Fails closed on missing or mismatched leases (no auto-creation for autonomous writes).
 * 6. Interactive writes:
 *    - Inserts placeholder row if missing via insertEmptyRowIfMissing().
 *    - Locks ProjectFileLease row via findByProjectIdAndCanonicalPathForUpdate().
 *    - Rejects with HTTP 409 CONFLICT if an active unexpired HELD autonomous lease exists.
 *    - Safely advances fencing token on RELEASED or expired leases to invalidate stale worker tokens.
 *    - Fails closed on token overflow (Long.MAX_VALUE).
 * 7. Obtains a fresh PostgreSQL clock timestamp after all row locks are held.
 * 8. Validates all target paths, symlink escapes, blocked directories, and SecretProtectionService
 *    before mutating any file on disk.
 * 9. Executes restricted filesystem operations (WRITE, CREATE, DELETE) using sibling temp files and
 *    atomic moves where supported, with rollback protection on partial batch failure.
 *
 * Transaction and Crash-Consistency Limits:
 * - PostgreSQL row locks and local filesystem writes are NOT a distributed atomic transaction.
 * - Failure before disk mutation: database rolls back, zero filesystem changes.
 * - Filesystem write failure: database rolls back, previously mutated batch files restored from backup.
 * - PostgreSQL commit failure after disk replacement: filesystem changes remain, database transaction
 *   rolls back. Result is ambiguous write outcome; recovery evidence is logged.
 * - Process crash between disk replacement and database commit: uncommitted database changes roll back
 *   on restart, but disk mutation may persist.
 */
@Service
public class PhysicalFileWriteTransactionExecutor {

    private static final Logger log = LoggerFactory.getLogger(PhysicalFileWriteTransactionExecutor.class);

    public static final Set<String> EDITABLE_EXTENSIONS = Set.of(
            "java",
            "js",
            "jsx",
            "mjs",
            "cjs",
            "ts",
            "tsx",
            "py",
            "kts",
            "gradle",
            "html",
            "css",
            "scss",
            "xml",
            "md",
            "sql",
            "properties",
            "yml",
            "yaml"
    );

    public static final Set<String> PERMITTED_JSON_MANIFEST_NAMES = Set.of(
            "package.json",
            "tsconfig.json",
            "jsconfig.json",
            "manifest.json",
            "plugin.json"
    );

    public static final Set<String> BLOCKED_DIRECTORIES = Set.of(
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
            ".aiforge-backups",
            ".aiforge_backup",
            ".aiforge_backups",
            ".aiforge-locks"
    );

    private final ProjectFileLeaseRepository leaseRepository;
    private final AgentTaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final ProjectFileLeaseService leaseService;
    private final SecretProtectionService secretProtectionService;

    @Autowired
    public PhysicalFileWriteTransactionExecutor(
            ProjectFileLeaseRepository leaseRepository,
            AgentTaskRepository taskRepository,
            ProjectRepository projectRepository,
            ProjectFileLeaseService leaseService,
            SecretProtectionService secretProtectionService
    ) {
        this.leaseRepository = Objects.requireNonNull(leaseRepository, "leaseRepository must not be null");
        this.taskRepository = Objects.requireNonNull(taskRepository, "taskRepository must not be null");
        this.projectRepository = Objects.requireNonNull(projectRepository, "projectRepository must not be null");
        this.leaseService = Objects.requireNonNull(leaseService, "leaseService must not be null");
        this.secretProtectionService = Objects.requireNonNull(secretProtectionService, "secretProtectionService must not be null");
    }

    public static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    public static String computeSha256Hex(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    public enum WriteAction {
        WRITE,
        CREATE,
        DELETE,
        RESTORE_BACKUP
    }

    public enum BackupPolicy {
        NONE,
        DURABLE
    }

    public enum ContentPolicy {
        RAW,
        PRESERVE_EXISTING_SECRETS
    }

    public record CanonicalFileWriteItem(
            String canonicalPath,
            WriteAction action,
            byte[] content,
            Long fencingToken,
            BackupPolicy backupPolicy,
            ContentPolicy contentPolicy,
            String backupId,
            String expectedCurrentHash
    ) {
        public CanonicalFileWriteItem {
            Objects.requireNonNull(canonicalPath, "canonicalPath must not be null");
            Objects.requireNonNull(action, "action must not be null");
            if (backupPolicy == null) {
                backupPolicy = BackupPolicy.NONE;
            }
            if (contentPolicy == null) {
                contentPolicy = ContentPolicy.RAW;
            }
            if (action != WriteAction.DELETE && action != WriteAction.RESTORE_BACKUP && content == null) {
                content = new byte[0];
            }
        }

        public CanonicalFileWriteItem(
                String canonicalPath,
                WriteAction action,
                byte[] content,
                Long fencingToken,
                BackupPolicy backupPolicy,
                ContentPolicy contentPolicy,
                String backupId
        ) {
            this(canonicalPath, action, content, fencingToken, backupPolicy, contentPolicy, backupId, null);
        }

        public CanonicalFileWriteItem(
                String canonicalPath,
                WriteAction action,
                byte[] content,
                Long fencingToken,
                BackupPolicy backupPolicy,
                ContentPolicy contentPolicy
        ) {
            this(canonicalPath, action, content, fencingToken, backupPolicy, contentPolicy, null, null);
        }

        public CanonicalFileWriteItem(
                String canonicalPath,
                WriteAction action,
                byte[] content,
                Long fencingToken,
                BackupPolicy backupPolicy
        ) {
            this(canonicalPath, action, content, fencingToken, backupPolicy, ContentPolicy.RAW, null, null);
        }

        public CanonicalFileWriteItem(
                String canonicalPath,
                WriteAction action,
                byte[] content,
                Long fencingToken
        ) {
            this(canonicalPath, action, content, fencingToken, BackupPolicy.NONE, ContentPolicy.RAW, null, null);
        }

        public CanonicalFileWriteItem(
                String canonicalPath,
                WriteAction action,
                byte[] content,
                Long fencingToken,
                String expectedCurrentHash
        ) {
            this(canonicalPath, action, content, fencingToken, BackupPolicy.NONE, ContentPolicy.RAW, null, expectedCurrentHash);
        }
    }

    public record PhysicalWriteSpec(
            User user,
            Long projectId,
            Path projectRoot,
            String taskId,
            String workerId,
            List<CanonicalFileWriteItem> items
    ) {
        public boolean isAutonomous() {
            return taskId != null && !taskId.isBlank();
        }
    }

    public record WriteResultItem(
            String canonicalPath,
            WriteAction action,
            long bytesWritten,
            long resultingFencingToken,
            Instant timestamp,
            String backupId,
            String contentHash
    ) {
        public WriteResultItem(
                String canonicalPath,
                WriteAction action,
                long bytesWritten,
                long resultingFencingToken,
                Instant timestamp,
                String backupId
        ) {
            this(canonicalPath, action, bytesWritten, resultingFencingToken, timestamp, backupId, null);
        }

        public WriteResultItem(
                String canonicalPath,
                WriteAction action,
                long bytesWritten,
                long resultingFencingToken,
                Instant timestamp
        ) {
            this(canonicalPath, action, bytesWritten, resultingFencingToken, timestamp, null, null);
        }
    }

    public record BatchWriteResult(
            boolean success,
            List<WriteResultItem> writtenFiles
    ) {}

    private record FileBackup(
            Path targetPath,
            boolean existedBefore,
            byte[] originalContent
    ) {}

    /**
     * Executes the guarded physical file writes within an isolated PostgreSQL transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public BatchWriteResult executeWriteInTransaction(PhysicalWriteSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("PhysicalWriteSpec must not be null");
        }
        if (spec.user() == null || spec.user().getEmail() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User must be authenticated");
        }
        if (spec.projectId() == null) {
            throw new IllegalArgumentException("Project ID must not be null");
        }
        if (spec.items() == null || spec.items().isEmpty()) {
            return new BatchWriteResult(true, Collections.emptyList());
        }

        // 1. Set PostgreSQL lock_timeout before the first row lock
        leaseService.trySetLockTimeout();

        // 2. Obtain initial PostgreSQL clock_timestamp() and fail closed
        Instant initialDbTime = leaseService.getCurrentTime();

        // 3. Validate project ownership
        Project project = projectRepository.findByIdAndUserEmail(spec.projectId(), spec.user().getEmail())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Project not found or not owned by user: " + spec.projectId()
                ));

        // 4. Ensure items are sorted in ascending canonical path order
        List<CanonicalFileWriteItem> sortedItems = spec.items().stream()
                .sorted(Comparator.comparing(CanonicalFileWriteItem::canonicalPath))
                .toList();

        AgentTask lockedTask = null;
        Map<String, ProjectFileLease> lockedLeases = new LinkedHashMap<>();

        if (spec.isAutonomous()) {
            // =========================================================================
            // AUTONOMOUS WRITE BRANCH
            // =========================================================================
            if (spec.workerId() == null || spec.workerId().isBlank()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Worker ID is required for autonomous write");
            }

            // Lock AgentTask row FIRST
            lockedTask = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                    spec.taskId(),
                    spec.user().getId(),
                    spec.projectId()
            ).orElseThrow(() -> new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Task '" + spec.taskId() + "' not associated with project '" + spec.projectId() + "' or user"
            ));

            // Validate task status strictly "running"
            if (lockedTask.getStatus() == null || !"running".equalsIgnoreCase(lockedTask.getStatus())) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Task '" + spec.taskId() + "' is not running (status: " + lockedTask.getStatus() + ")"
                );
            }

            // Validate user, project, and worker matching
            if (!project.getUserEmail().equalsIgnoreCase(spec.user().getEmail())
                    || !lockedTask.getUser().getId().equals(spec.user().getId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Task user mismatch");
            }
            if (lockedTask.getProject() == null || !lockedTask.getProject().getId().equals(spec.projectId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Task project mismatch");
            }
            if (lockedTask.getWorkerId() == null || !lockedTask.getWorkerId().equals(spec.workerId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Worker ID mismatch for task '" + spec.taskId() + "'");
            }

            // Validate task lease expiry
            if (lockedTask.getLeaseExpiresAt() == null || !lockedTask.getLeaseExpiresAt().isAfter(initialDbTime)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Worker lease on task '" + spec.taskId() + "' is expired or inactive");
            }

            // Lock all ProjectFileLease rows in ascending canonical path order
            for (CanonicalFileWriteItem item : sortedItems) {
                ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(
                        spec.projectId(),
                        item.canonicalPath()
                ).orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Missing autonomous file lease for: " + item.canonicalPath()
                ));

                if (!ProjectFileLease.STATE_HELD.equals(lease.getState())) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "File lease is not HELD for: " + item.canonicalPath() + " (state: " + lease.getState() + ")"
                    );
                }

                if (!spec.taskId().equals(lease.getTaskId()) || !spec.workerId().equals(lease.getWorkerId())) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "File lease task/worker mismatch for: " + item.canonicalPath()
                    );
                }

                if (item.fencingToken() == null || lease.getFencingToken() != item.fencingToken().longValue()) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "Stale or mismatched fencing token for: " + item.canonicalPath()
                                    + " (expected: " + item.fencingToken() + ", current: " + lease.getFencingToken() + ")"
                    );
                }

                if (lease.getLeaseExpiresAt() == null || !lease.getLeaseExpiresAt().isAfter(initialDbTime)) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "File lease has expired for: " + item.canonicalPath()
                    );
                }

                lockedLeases.put(item.canonicalPath(), lease);
            }
        } else {
            // =========================================================================
            // INTERACTIVE WRITE BRANCH
            // =========================================================================
            for (CanonicalFileWriteItem item : sortedItems) {
                // Ensure placeholder row exists before locking
                leaseRepository.insertEmptyRowIfMissing(spec.projectId(), item.canonicalPath());

                // Lock row in ascending canonical path order
                ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(
                        spec.projectId(),
                        item.canonicalPath()
                ).orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Missing file lease row after placeholder insertion: " + item.canonicalPath()
                ));

                boolean isHeld = ProjectFileLease.STATE_HELD.equals(lease.getState());
                boolean isUnexpired = lease.getLeaseExpiresAt() != null && lease.getLeaseExpiresAt().isAfter(initialDbTime);
                boolean hasTask = lease.getTaskId() != null && !lease.getTaskId().isBlank();

                if (isHeld && isUnexpired && hasTask) {
                    throw new ResponseStatusException(
                            HttpStatus.CONFLICT,
                            "File is currently leased by autonomous task '" + lease.getTaskId() + "': " + item.canonicalPath()
                    );
                }

                // Advance fencing token safely on released or expired leases
                if (lease.getFencingToken() == Long.MAX_VALUE) {
                    throw new ResponseStatusException(
                            HttpStatus.INTERNAL_SERVER_ERROR,
                            "Fencing token overflow for: " + item.canonicalPath()
                    );
                }

                lease.setFencingToken(lease.getFencingToken() + 1);
                lease.setState(ProjectFileLease.STATE_RELEASED);
                lease.setTaskId("");
                lease.setWorkerId("");
                lease.setUpdatedAt(initialDbTime);
                lease.setLastWriteAt(initialDbTime);
                leaseRepository.save(lease);

                lockedLeases.put(item.canonicalPath(), lease);
            }
        }

        // 5. Obtain a fresh PostgreSQL timestamp after all row locks are held
        Instant postLockDbTime = leaseService.getCurrentTime();

        // Re-verify expiry timestamps using postLockDbTime for autonomous operations
        if (spec.isAutonomous()) {
            if (lockedTask.getLeaseExpiresAt() == null || !lockedTask.getLeaseExpiresAt().isAfter(postLockDbTime)) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Task lease expired while acquiring row locks for task: " + spec.taskId()
                );
            }
            for (Map.Entry<String, ProjectFileLease> entry : lockedLeases.entrySet()) {
                ProjectFileLease lease = entry.getValue();
                if (lease.getLeaseExpiresAt() == null || !lease.getLeaseExpiresAt().isAfter(postLockDbTime)) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "File lease expired while acquiring row locks for: " + entry.getKey()
                    );
                }
                lease.setLastWriteAt(postLockDbTime);
                lease.setUpdatedAt(postLockDbTime);
                leaseRepository.save(lease);
            }
        }

        // 6. Resolve safe real project root and enforce authoritative root match
        if (project.getProjectPath() == null || project.getProjectPath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Authoritative projectPath is empty for project: " + spec.projectId());
        }
        Path authoritativeRoot = Paths.get(project.getProjectPath()).toAbsolutePath().normalize();
        if (!Files.exists(authoritativeRoot) || !Files.isDirectory(authoritativeRoot)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Authoritative project root does not exist: " + authoritativeRoot);
        }
        Path realAuthoritativeRoot;
        try {
            realAuthoritativeRoot = authoritativeRoot.toRealPath();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot resolve real authoritative project root path: " + authoritativeRoot, e);
        }

        if (spec.projectRoot() == null) {
            throw new SecurityException("Supplied projectRoot in spec must not be null");
        }
        Path specRoot = spec.projectRoot().toAbsolutePath().normalize();
        if (!Files.exists(specRoot) || !Files.isDirectory(specRoot)) {
            throw new SecurityException("Supplied spec projectRoot does not exist or is not a directory: " + specRoot);
        }
        Path realSpecRoot;
        try {
            realSpecRoot = specRoot.toRealPath();
        } catch (IOException e) {
            throw new SecurityException("Cannot resolve real spec projectRoot path: " + specRoot, e);
        }

        if (!realSpecRoot.equals(realAuthoritativeRoot)) {
            throw new SecurityException("Supplied spec projectRoot does not match authoritative project root for project " + spec.projectId()
                    + " (spec: " + realSpecRoot + ", authoritative: " + realAuthoritativeRoot + ")");
        }

        Path realProjectRoot = realAuthoritativeRoot;

        // 7. Pre-validate ALL files in the batch before mutating any file
        for (CanonicalFileWriteItem item : sortedItems) {
            validatePathAndPreconditions(realProjectRoot, item);
        }

        // 8. Execute restricted physical file mutations with rollback tracking
        List<FileBackup> backups = new ArrayList<>();
        List<WriteResultItem> results = new ArrayList<>();
        Map<String, String> durableBackupIds = new HashMap<>();
        Map<String, byte[]> preparedContents = new HashMap<>();
        Map<String, String> preparedContentHashes = new HashMap<>();
        int mutatedCount = 0;

        try {
            // First pass: capture in-memory backups, durable backups, and prepare contents under lock
            for (CanonicalFileWriteItem item : sortedItems) {
                Path targetPath = realProjectRoot.resolve(item.canonicalPath()).normalize();
                boolean exists = Files.exists(targetPath);
                byte[] originalBytes = (exists && Files.isRegularFile(targetPath)) ? Files.readAllBytes(targetPath) : null;
                backups.add(new FileBackup(targetPath, exists, originalBytes));

                if (item.action() == WriteAction.RESTORE_BACKUP) {
                    if (!exists || originalBytes == null) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target file does not exist to rollback: " + item.canonicalPath());
                    }

                    // 5 & 6. Read current target bytes under lock and compute SHA-256
                    String currentHash = computeSha256Hex(originalBytes);

                    // 7 & 8. Compare against expectedCurrentHash using constant-time comparison
                    byte[] currentHashBytes = currentHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                    byte[] expectedHashBytes = item.expectedCurrentHash().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);

                    if (!MessageDigest.isEqual(currentHashBytes, expectedHashBytes)) {
                        log.warn("Stale rollback conflict for {}: expected hash {}, but target has {}",
                                item.canonicalPath(), item.expectedCurrentHash(), currentHash);
                        throw new ResponseStatusException(
                                HttpStatus.CONFLICT,
                                "Target file content has changed since the edit was applied: expected hash "
                                        + item.expectedCurrentHash() + ", but found " + currentHash
                        );
                    }

                    // 10. Only after a successful hash match:
                    Path realBackupDir = getAndValidateBackupDirectory(realProjectRoot);
                    Path backupPath = realBackupDir.resolve(item.backupId()).normalize();
                    Path realBackupPath = backupPath.toRealPath();
                    byte[] restoredBytes = Files.readAllBytes(realBackupPath);
                    preparedContents.put(item.canonicalPath(), restoredBytes);
                    preparedContentHashes.put(item.canonicalPath(), computeSha256Hex(restoredBytes));

                    // Recovery evidence: capture pre-rollback target bytes in a new durable backup before restoring
                    String recoveryBackupId = performDurableBackup(realProjectRoot, item.canonicalPath(), originalBytes);
                    durableBackupIds.put(item.canonicalPath(), recoveryBackupId);
                } else {
                    if (item.action() == WriteAction.WRITE && item.expectedCurrentHash() != null && !item.expectedCurrentHash().isBlank()) {
                        if (!exists || originalBytes == null) {
                            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target file does not exist for WRITE: " + item.canonicalPath());
                        }

                        String currentHash = computeSha256Hex(originalBytes);
                        byte[] currentHashBytes = currentHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                        byte[] expectedHashBytes = item.expectedCurrentHash().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);

                        if (!MessageDigest.isEqual(currentHashBytes, expectedHashBytes)) {
                            log.warn("Stale forward edit conflict for {}: expected base hash {}, but target disk has {}",
                                    item.canonicalPath(), item.expectedCurrentHash(), currentHash);
                            throw new ResponseStatusException(
                                    HttpStatus.CONFLICT,
                                    "Target file content has changed since the edit was prepared: expected hash "
                                            + item.expectedCurrentHash() + ", but found " + currentHash
                            );
                        }
                    }

                    if (item.backupPolicy() == BackupPolicy.DURABLE) {
                        if (exists && Files.isRegularFile(targetPath) && originalBytes != null) {
                            String backupId = performDurableBackup(realProjectRoot, item.canonicalPath(), originalBytes);
                            durableBackupIds.put(item.canonicalPath(), backupId);
                        }
                    }

                    byte[] finalContent = item.content();
                    if (item.contentPolicy() == ContentPolicy.PRESERVE_EXISTING_SECRETS) {
                        if (exists && originalBytes != null) {
                            String originalText = new String(originalBytes, StandardCharsets.UTF_8);
                            String proposedText = new String(finalContent, StandardCharsets.UTF_8);
                            String restoredText = secretProtectionService.restoreSecrets(originalText, proposedText);
                            finalContent = restoredText.getBytes(StandardCharsets.UTF_8);
                        }
                    }
                    preparedContents.put(item.canonicalPath(), finalContent);
                    preparedContentHashes.put(item.canonicalPath(), computeSha256Hex(finalContent));
                }
            }

            // Second pass: mutate each file
            for (int i = 0; i < sortedItems.size(); i++) {
                CanonicalFileWriteItem item = sortedItems.get(i);
                Path targetPath = realProjectRoot.resolve(item.canonicalPath()).normalize();
                byte[] contentToWrite = preparedContents.get(item.canonicalPath());
                long bytesWritten = 0;

                // Recheck target file content as close as practical to replacement operation
                if ((item.action() == WriteAction.RESTORE_BACKUP || item.action() == WriteAction.WRITE)
                        && item.expectedCurrentHash() != null && !item.expectedCurrentHash().isBlank()) {
                    byte[] recheckBytes = Files.readAllBytes(targetPath);
                    String recheckHash = computeSha256Hex(recheckBytes);
                    byte[] recheckHashBytes = recheckHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                    byte[] expectedHashBytes = item.expectedCurrentHash().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                    if (!MessageDigest.isEqual(recheckHashBytes, expectedHashBytes)) {
                        String msg = item.action() == WriteAction.RESTORE_BACKUP
                                ? "Target file content changed immediately before restoration (stale rollback rejected)"
                                : "Target file content changed immediately before write (stale forward write rejected)";
                        throw new ResponseStatusException(HttpStatus.CONFLICT, msg);
                    }
                }

                switch (item.action()) {
                    case WRITE, RESTORE_BACKUP -> {
                        bytesWritten = performAtomicWrite(realProjectRoot, targetPath, contentToWrite);
                    }
                    case CREATE -> {
                        Path parent = targetPath.getParent();
                        if (parent != null && !Files.exists(parent)) {
                            Files.createDirectories(parent);
                        }
                        bytesWritten = performAtomicWrite(realProjectRoot, targetPath, contentToWrite);
                    }
                    case DELETE -> {
                        Files.delete(targetPath);
                        bytesWritten = 0;
                    }
                }
                mutatedCount++;

                ProjectFileLease lease = lockedLeases.get(item.canonicalPath());
                long resultingToken = lease != null ? lease.getFencingToken() : 0L;
                String backupId = durableBackupIds.get(item.canonicalPath());
                String contentHash = preparedContentHashes.get(item.canonicalPath());
                results.add(new WriteResultItem(
                        item.canonicalPath(),
                        item.action(),
                        bytesWritten,
                        resultingToken,
                        postLockDbTime,
                        backupId,
                        contentHash
                ));
            }
        } catch (ResponseStatusException rse) {
            throw rse;
        } catch (SecurityException se) {
            throw se;
        } catch (Exception ioEx) {
            log.error("Filesystem write failure during batch mutation. Rolling back disk mutations...", ioEx);
            boolean rollbackFailed = false;
            for (int i = mutatedCount - 1; i >= 0; i--) {
                FileBackup backup = backups.get(i);
                try {
                    if (backup.existedBefore()) {
                        Files.write(backup.targetPath(), backup.originalContent(),
                                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    } else {
                        Files.deleteIfExists(backup.targetPath());
                    }
                } catch (Exception rollbackEx) {
                    rollbackFailed = true;
                    log.error("Failed to restore backup for {}: {}", backup.targetPath(), rollbackEx.getMessage(), rollbackEx);
                    ioEx.addSuppressed(rollbackEx);
                }
            }
            String message = rollbackFailed
                    ? "Filesystem mutation failed and rollback restoration also failed: " + ioEx.getMessage()
                    : "Filesystem mutation failed: " + ioEx.getMessage();
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    message,
                    ioEx
            );
        }

        return new BatchWriteResult(true, Collections.unmodifiableList(results));
    }

    public static boolean isInsideBlockedDirectory(Path root, Path targetFile, String canonicalPath) {
        if (canonicalPath != null) {
            for (String segment : canonicalPath.split("/")) {
                if (BLOCKED_DIRECTORIES.contains(segment.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        if (root != null && targetFile != null) {
            try {
                Path relative = root.relativize(targetFile.normalize());
                for (Path part : relative) {
                    if (BLOCKED_DIRECTORIES.contains(part.toString().toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                }
            } catch (IllegalArgumentException ignored) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasEditableExtension(Path path) {
        if (path == null || path.getFileName() == null) {
            return false;
        }
        String fileName = path.getFileName().toString();
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == fileName.length() - 1) {
            return false;
        }
        String extension = fileName.substring(dotIndex + 1).toLowerCase(Locale.ROOT);
        if ("json".equals(extension)) {
            return PERMITTED_JSON_MANIFEST_NAMES.contains(fileName.toLowerCase(Locale.ROOT));
        }
        return EDITABLE_EXTENSIONS.contains(extension);
    }

    private void validatePathAndPreconditions(Path realProjectRoot, CanonicalFileWriteItem item) {
        String canonicalPath = item.canonicalPath();

        // 1. Reject blocked directories
        if (isInsideBlockedDirectory(realProjectRoot, realProjectRoot.resolve(canonicalPath).normalize(), canonicalPath)) {
            throw new SecurityException("Modification inside generated or protected directory is blocked: " + canonicalPath);
        }

        // 2. Reject unsupported file extensions
        Path targetPath = realProjectRoot.resolve(canonicalPath).normalize();
        if (!hasEditableExtension(targetPath)) {
            throw new SecurityException("File extension is not permitted for editing: " + canonicalPath);
        }

        // 3. Reject path traversal escaping project root
        if (!targetPath.startsWith(realProjectRoot)) {
            throw new SecurityException("Path escapes project root: " + canonicalPath);
        }

        // 4. Validate symlinks and real path containment
        if (Files.exists(targetPath)) {
            if (Files.isSymbolicLink(targetPath)) {
                throw new SecurityException("Target file cannot be a symbolic link: " + canonicalPath);
            }
            try {
                Path realTarget = targetPath.toRealPath();
                if (!realTarget.startsWith(realProjectRoot)) {
                    throw new SecurityException("Target file resolves outside project root: " + canonicalPath);
                }
                if (isInsideBlockedDirectory(realProjectRoot, realTarget, canonicalPath)) {
                    throw new SecurityException("Target file real path resolves inside blocked directory: " + canonicalPath);
                }
            } catch (IOException e) {
                throw new SecurityException("Failed to resolve real path for target: " + canonicalPath, e);
            }
        } else {
            Path parent = targetPath.getParent();
            if (parent != null && Files.exists(parent)) {
                try {
                    Path realParent = parent.toRealPath();
                    if (!realParent.startsWith(realProjectRoot)) {
                        throw new SecurityException("Parent directory resolves outside project root: " + canonicalPath);
                    }
                    if (isInsideBlockedDirectory(realProjectRoot, realParent, canonicalPath)) {
                        throw new SecurityException("Parent directory real path resolves inside blocked directory: " + canonicalPath);
                    }
                } catch (IOException e) {
                    throw new SecurityException("Failed to resolve real path for parent: " + canonicalPath, e);
                }
            }
        }

        // 5. Secret protection validation
        if (!secretProtectionService.isFileAllowed(targetPath)) {
            throw new SecurityException("File path is blocked by secret protection policy: " + canonicalPath);
        }

        // 6. Precondition validation based on Action
        switch (item.action()) {
            case WRITE, RESTORE_BACKUP -> {
                if (!Files.exists(targetPath) || !Files.isRegularFile(targetPath)) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target file does not exist for " + item.action() + ": " + canonicalPath);
                }
            }
            case CREATE -> {
                if (Files.exists(targetPath)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Target file already exists for CREATE: " + canonicalPath);
                }
            }
            case DELETE -> {
                if (!Files.exists(targetPath)) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target file does not exist for DELETE: " + canonicalPath);
                }
            }
        }

        // 7. RESTORE_BACKUP specific validation
        if (item.action() == WriteAction.RESTORE_BACKUP) {
            validateRestoreBackupItem(realProjectRoot, item);
        }

        // Forward WRITE expectedCurrentHash format validation if provided
        if (item.action() == WriteAction.WRITE && item.expectedCurrentHash() != null && !item.expectedCurrentHash().isBlank()) {
            if (!SHA256_HEX_PATTERN.matcher(item.expectedCurrentHash()).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed expectedCurrentHash: must be 64-character hexadecimal SHA-256 string");
            }
        }
    }

    private void validateRestoreBackupItem(Path realProjectRoot, CanonicalFileWriteItem item) {
        String backupId = item.backupId();
        if (backupId == null || backupId.isBlank()) {
            throw new IllegalArgumentException("Backup ID cannot be empty for RESTORE_BACKUP");
        }
        if (backupId.contains("/") || backupId.contains("\\") || backupId.contains("..")) {
            throw new SecurityException("Invalid backup ID: contains directory traversal characters");
        }
        if (backupId.length() > 255 || backupId.chars().anyMatch(Character::isISOControl)) {
            throw new SecurityException("Invalid backup ID: length exceeds limit or contains control characters");
        }
        if (!backupId.endsWith(".bak")) {
            throw new SecurityException("Invalid backup ID: must end with .bak");
        }

        // Validate that backup belongs to the requested canonical target file
        String relativeName = item.canonicalPath().replace("\\", "__").replace("/", "__");
        String expectedSuffix = "__" + relativeName + ".bak";
        if (!backupId.endsWith(expectedSuffix)) {
            throw new SecurityException("Backup does not belong to the requested target file: " + item.canonicalPath());
        }

        String expectedCurrentHash = item.expectedCurrentHash();
        if (expectedCurrentHash == null || expectedCurrentHash.isBlank()) {
            throw new IllegalArgumentException("expectedCurrentHash cannot be empty for RESTORE_BACKUP");
        }
        if (!SHA256_HEX_PATTERN.matcher(expectedCurrentHash).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed expectedCurrentHash: must be 64-character hexadecimal SHA-256 string");
        }

        Path realBackupDir;
        try {
            realBackupDir = getAndValidateBackupDirectory(realProjectRoot);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to resolve backup directory", e);
        }
        Path backupPath = realBackupDir.resolve(backupId).normalize();
        if (!backupPath.startsWith(realBackupDir)) {
            throw new SecurityException("Backup file escapes backup directory: " + backupId);
        }
        if (!Files.exists(backupPath)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Backup file does not exist: " + backupId);
        }
        if (!Files.isRegularFile(backupPath)) {
            throw new SecurityException("Backup is not a regular file: " + backupId);
        }
        if (Files.isSymbolicLink(backupPath)) {
            throw new SecurityException("Backup file cannot be a symbolic link: " + backupId);
        }
        Path realBackupPath;
        try {
            realBackupPath = backupPath.toRealPath();
        } catch (IOException e) {
            throw new SecurityException("Failed to resolve real path for backup: " + backupId, e);
        }
        if (!realBackupPath.startsWith(realBackupDir)) {
            throw new SecurityException("Backup symlink outside allowed backup directory is blocked: " + backupId);
        }
        if (!Files.isRegularFile(realBackupPath)) {
            throw new SecurityException("Resolved backup is not a regular file: " + backupId);
        }
    }

    protected long performAtomicWrite(Path realProjectRoot, Path targetPath, byte[] content) throws IOException {
        Path parent = targetPath.getParent();
        if (parent == null || !Files.exists(parent)) {
            parent = realProjectRoot;
        }
        Path tempFile = Files.createTempFile(parent, ".aiforge-tmp-", ".tmp");
        try {
            Files.write(tempFile, content, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(tempFile, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveEx) {
                Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            return content.length;
        } finally {
            try {
                Files.deleteIfExists(tempFile);
            } catch (Exception ignored) {}
        }
    }

    protected String performDurableBackup(Path realProjectRoot, String canonicalPath, byte[] originalBytes) throws IOException {
        Path realBackupDir = getAndValidateBackupDirectory(realProjectRoot);

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        String uniqueId = UUID.randomUUID().toString().replace("-", "");
        String relativeName = canonicalPath.replace("\\", "__").replace("/", "__");
        String backupName = timestamp + "-" + uniqueId + "__" + relativeName + ".bak";

        Path tempBackup = Files.createTempFile(realBackupDir, ".backup-tmp-", ".tmp");
        try {
            Files.write(tempBackup, originalBytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            Path finalBackupPath = realBackupDir.resolve(backupName);
            if (!finalBackupPath.normalize().startsWith(realBackupDir)) {
                throw new SecurityException("Backup path traversal blocked: " + backupName);
            }
            try {
                Files.move(tempBackup, finalBackupPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveEx) {
                Files.move(tempBackup, finalBackupPath, StandardCopyOption.REPLACE_EXISTING);
            }
            return backupName;
        } finally {
            try {
                Files.deleteIfExists(tempBackup);
            } catch (Exception ignored) {}
        }
    }

    protected Path getAndValidateBackupDirectory(Path realProjectRoot) throws IOException {
        Path backupDir = realProjectRoot.resolve(".aiforge-backups");
        if (!Files.exists(backupDir)) {
            Files.createDirectories(backupDir);
        }
        if (Files.isSymbolicLink(backupDir)) {
            throw new SecurityException("Backup directory cannot be a symbolic link: " + backupDir);
        }
        Path realBackupDir = backupDir.toRealPath();
        if (!realBackupDir.startsWith(realProjectRoot)) {
            throw new SecurityException("Backup directory symlink escape is blocked: " + backupDir);
        }
        return realBackupDir;
    }
}
