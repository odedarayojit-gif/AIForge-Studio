package com.aiforge.backend.service;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeoutException;

/**
 * Production Guarded Project File Writer Service.
 *
 * Orchestrates OS-level sidecar locking around database transactions and physical file writes.
 * This class is strictly NON-TRANSACTIONAL and must NEVER have {@code @Transactional}.
 *
 * Guarantees & Constraints:
 * 1. Checks {@code TransactionSynchronizationManager.isActualTransactionActive()} before acquiring
 *    any OS sidecar lock. Rejects immediately if an outer transaction is active to prevent
 *    cross-process deadlocks while holding database connections.
 * 2. Canonicalizes relative paths using Stage 1/2 traversal and Unicode normalization rules.
 * 3. Deduplicates and sorts paths lexicographically.
 * 4. Acquires OS byte-range sidecar locks via {@link ProjectFileSidecarLock}.
 * 5. While holding all sidecar locks, delegates to the transactional proxy
 *    {@link PhysicalFileWriteTransactionExecutor}.
 * 6. Keeps all sidecar locks open until the transaction commits or rolls back.
 * 7. Releases sidecar locks in reverse order in finally / try-with-resources.
 * 8. Does not implement ThreadLocal reentrancy.
 * 9. Does not invoke LLM, build, compiler, network, or browser operations.
 *
 * Transaction & Crash-Consistency Limits:
 * - PostgreSQL transactions and filesystem writes cannot form an atomic two-phase commit.
 * - Failure before disk mutation: zero filesystem changes.
 * - Filesystem write failure: database transaction aborts, disk changes rolled back from backup.
 * - Database commit failure after disk replacement: reported as ambiguous write outcome;
 *   evidence is preserved in logs.
 * - Process crash between disk mutation and database commit: database transaction rolls back,
 *   disk changes persist.
 *
 * NOTE: Existing writers (ProjectFileEditService, CodeAgentService, BatchFixApplyService, etc.)
 * remain unprotected until integrated in subsequent phases.
 */
@Service
public class GuardedProjectFileWriterService {

    private static final Logger log = LoggerFactory.getLogger(GuardedProjectFileWriterService.class);

    private final ProjectFileSidecarLock sidecarLock;
    private final PhysicalFileWriteTransactionExecutor executor;
    private final ProjectRepository projectRepository;

    @Autowired
    public GuardedProjectFileWriterService(
            ProjectFileSidecarLock sidecarLock,
            PhysicalFileWriteTransactionExecutor executor,
            ProjectRepository projectRepository
    ) {
        this.sidecarLock = Objects.requireNonNull(sidecarLock, "sidecarLock must not be null");
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.projectRepository = Objects.requireNonNull(projectRepository, "projectRepository must not be null");
    }

    public record FileWriteItem(
            String rawPath,
            PhysicalFileWriteTransactionExecutor.WriteAction action,
            byte[] content,
            Long fencingToken,
            PhysicalFileWriteTransactionExecutor.BackupPolicy backupPolicy,
            PhysicalFileWriteTransactionExecutor.ContentPolicy contentPolicy,
            String backupId,
            String expectedCurrentHash
    ) {
        public FileWriteItem {
            Objects.requireNonNull(rawPath, "rawPath must not be null");
            Objects.requireNonNull(action, "action must not be null");
            if (backupPolicy == null) {
                backupPolicy = PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE;
            }
            if (contentPolicy == null) {
                contentPolicy = PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW;
            }
            if (action != PhysicalFileWriteTransactionExecutor.WriteAction.DELETE &&
                action != PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP &&
                content == null) {
                content = new byte[0];
            }
        }

        public FileWriteItem(
                String rawPath,
                PhysicalFileWriteTransactionExecutor.WriteAction action,
                byte[] content,
                Long fencingToken,
                PhysicalFileWriteTransactionExecutor.BackupPolicy backupPolicy,
                PhysicalFileWriteTransactionExecutor.ContentPolicy contentPolicy,
                String backupId
        ) {
            this(rawPath, action, content, fencingToken, backupPolicy, contentPolicy, backupId, null);
        }

        public FileWriteItem(
                String rawPath,
                PhysicalFileWriteTransactionExecutor.WriteAction action,
                byte[] content,
                Long fencingToken,
                PhysicalFileWriteTransactionExecutor.BackupPolicy backupPolicy,
                PhysicalFileWriteTransactionExecutor.ContentPolicy contentPolicy
        ) {
            this(rawPath, action, content, fencingToken, backupPolicy, contentPolicy, null, null);
        }

        public FileWriteItem(
                String rawPath,
                PhysicalFileWriteTransactionExecutor.WriteAction action,
                byte[] content,
                Long fencingToken,
                PhysicalFileWriteTransactionExecutor.BackupPolicy backupPolicy
        ) {
            this(rawPath, action, content, fencingToken, backupPolicy, PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW, null, null);
        }

        public FileWriteItem(
                String rawPath,
                PhysicalFileWriteTransactionExecutor.WriteAction action,
                byte[] content,
                Long fencingToken
        ) {
            this(rawPath, action, content, fencingToken, PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE, PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW, null, null);
        }

        public static FileWriteItem ofWrite(String rawPath, String content, Long fencingToken) {
            return ofWrite(rawPath, content, fencingToken, PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE);
        }

        public static FileWriteItem ofWrite(String rawPath, String content, Long fencingToken, PhysicalFileWriteTransactionExecutor.BackupPolicy backupPolicy) {
            return new FileWriteItem(rawPath, PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                    content != null ? content.getBytes(StandardCharsets.UTF_8) : new byte[0], fencingToken, backupPolicy, PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW);
        }

        public static FileWriteItem ofCreate(String rawPath, String content, Long fencingToken) {
            return new FileWriteItem(rawPath, PhysicalFileWriteTransactionExecutor.WriteAction.CREATE,
                    content != null ? content.getBytes(StandardCharsets.UTF_8) : new byte[0], fencingToken, PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE, PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW);
        }

        public static FileWriteItem ofDelete(String rawPath, Long fencingToken) {
            return new FileWriteItem(rawPath, PhysicalFileWriteTransactionExecutor.WriteAction.DELETE,
                    null, fencingToken, PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE, PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW);
        }

        public static FileWriteItem ofInteractiveWrite(String rawPath, String content) {
            return ofWrite(rawPath, content, null, PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE);
        }

        public static FileWriteItem ofInteractiveWrite(String rawPath, String content, PhysicalFileWriteTransactionExecutor.BackupPolicy backupPolicy) {
            return ofWrite(rawPath, content, null, backupPolicy);
        }

        public static FileWriteItem ofInteractiveDurableWrite(String rawPath, String content) {
            return ofWrite(rawPath, content, null, PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE);
        }

        public static FileWriteItem ofInteractiveGuardedUpdate(String rawPath, String content) {
            return ofInteractiveGuardedUpdate(rawPath, content, null);
        }

        public static FileWriteItem ofInteractiveGuardedUpdate(String rawPath, String content, String expectedCurrentHash) {
            return new FileWriteItem(
                    rawPath,
                    PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                    content != null ? content.getBytes(StandardCharsets.UTF_8) : new byte[0],
                    null,
                    PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                    PhysicalFileWriteTransactionExecutor.ContentPolicy.PRESERVE_EXISTING_SECRETS,
                    null,
                    expectedCurrentHash
            );
        }

        public static FileWriteItem ofInteractiveRestoreBackup(String rawPath, String backupId, String expectedCurrentHash) {
            if (backupId == null || backupId.isBlank()) {
                throw new IllegalArgumentException("Backup ID cannot be empty");
            }
            if (expectedCurrentHash == null || expectedCurrentHash.isBlank()) {
                throw new IllegalArgumentException("Expected current hash cannot be empty");
            }
            return new FileWriteItem(
                    rawPath,
                    PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                    null,
                    null,
                    PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                    PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                    backupId,
                    expectedCurrentHash
            );
        }

        public static FileWriteItem ofInteractiveRestoreBackup(String rawPath, String backupId) {
            if (backupId == null || backupId.isBlank()) {
                throw new IllegalArgumentException("Backup ID cannot be empty");
            }
            return ofInteractiveRestoreBackup(rawPath, backupId, null);
        }

        public static FileWriteItem ofInteractiveCreate(String rawPath, String content) {
            return ofCreate(rawPath, content, null);
        }

        public static FileWriteItem ofInteractiveDelete(String rawPath) {
            return ofDelete(rawPath, null);
        }
    }

    public record SingleWriteRequest(
            User user,
            Long projectId,
            String taskId,
            String workerId,
            FileWriteItem item
    ) {
        public boolean isAutonomous() {
            return taskId != null && !taskId.isBlank();
        }
    }

    public record BatchWriteRequest(
            User user,
            Long projectId,
            String taskId,
            String workerId,
            List<FileWriteItem> items
    ) {
        public boolean isAutonomous() {
            return taskId != null && !taskId.isBlank();
        }
    }

    /**
     * Executes a single-file guarded write: acquires OS sidecar lock, then runs transactional execution.
     */
    public PhysicalFileWriteTransactionExecutor.WriteResultItem executeWrite(SingleWriteRequest request) {
        // 1. Guard against active outer Spring database transaction
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Cannot acquire OS sidecar locks while a database transaction is active");
        }

        if (request == null) {
            throw new IllegalArgumentException("SingleWriteRequest must not be null");
        }
        if (request.user() == null || request.user().getEmail() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User must be authenticated");
        }
        if (request.projectId() == null) {
            throw new IllegalArgumentException("Project ID must not be null");
        }
        if (request.item() == null) {
            throw new IllegalArgumentException("FileWriteItem must not be null");
        }

        // 2. Resolve safe project root
        Project project = projectRepository.findByIdAndUserEmail(request.projectId(), request.user().getEmail())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Project not found or not owned by user: " + request.projectId()
                ));

        Path projectRoot = Paths.get(project.getProjectPath()).toAbsolutePath().normalize();
        if (!Files.exists(projectRoot) || !Files.isDirectory(projectRoot)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project root does not exist: " + projectRoot);
        }

        // 3. Canonicalize relative path
        String canonicalPath = ProjectFileSidecarLock.canonicalizePath(request.item().rawPath());

        // 4. Acquire OS sidecar lock; keep open until transaction commit/rollback
        try (ProjectFileSidecarLock.SidecarLockHandle handle = sidecarLock.acquireLock(projectRoot, canonicalPath)) {
            PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem canonicalItem =
                    new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                            canonicalPath,
                            request.item().action(),
                            request.item().content(),
                            request.item().fencingToken(),
                            request.item().backupPolicy(),
                            request.item().contentPolicy(),
                            request.item().backupId(),
                            request.item().expectedCurrentHash()
                    );

            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                    new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                            request.user(),
                            request.projectId(),
                            projectRoot,
                            request.taskId(),
                            request.workerId(),
                            List.of(canonicalItem)
                    );

            PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult = executor.executeWriteInTransaction(spec);
            if (batchResult.writtenFiles().isEmpty()) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "No files written");
            }
            return batchResult.writtenFiles().get(0);
        } catch (TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Timed out waiting for file sidecar lock: " + canonicalPath, e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "I/O error during sidecar lock on: " + canonicalPath, e);
        }
    }

    /**
     * Executes a batch multi-file guarded write: deduplicates and sorts paths, acquires OS sidecar locks,
     * then executes transactional write with reverse-order lock release.
     */
    public PhysicalFileWriteTransactionExecutor.BatchWriteResult executeBatchWrite(BatchWriteRequest request) {
        // 1. Guard against active outer Spring database transaction
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Cannot acquire OS sidecar locks while a database transaction is active");
        }

        if (request == null) {
            throw new IllegalArgumentException("BatchWriteRequest must not be null");
        }
        if (request.user() == null || request.user().getEmail() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User must be authenticated");
        }
        if (request.projectId() == null) {
            throw new IllegalArgumentException("Project ID must not be null");
        }
        if (request.items() == null || request.items().isEmpty()) {
            return new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, Collections.emptyList());
        }

        // 2. Resolve safe project root
        Project project = projectRepository.findByIdAndUserEmail(request.projectId(), request.user().getEmail())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Project not found or not owned by user: " + request.projectId()
                ));

        Path projectRoot = Paths.get(project.getProjectPath()).toAbsolutePath().normalize();
        if (!Files.exists(projectRoot) || !Files.isDirectory(projectRoot)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project root does not exist: " + projectRoot);
        }

        // 3. Canonicalize, deduplicate by canonical path, and sort lexicographically
        Map<String, PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem> uniqueCanonicalItems = new LinkedHashMap<>();
        for (FileWriteItem item : request.items()) {
            String canonical = ProjectFileSidecarLock.canonicalizePath(item.rawPath());
            uniqueCanonicalItems.put(canonical, new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                    canonical,
                    item.action(),
                    item.content(),
                    item.fencingToken(),
                    item.backupPolicy(),
                    item.contentPolicy(),
                    item.backupId(),
                    item.expectedCurrentHash()
            ));
        }

        List<PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem> sortedItems = uniqueCanonicalItems.values().stream()
                .sorted(Comparator.comparing(PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem::canonicalPath))
                .toList();

        List<String> canonicalPaths = sortedItems.stream()
                .map(PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem::canonicalPath)
                .toList();

        // 4. Acquire OS multi-file sidecar locks in sorted order
        try (ProjectFileSidecarLock.MultiSidecarLockHandle multiHandle =
                     sidecarLock.acquireMultiLocks(projectRoot, canonicalPaths, ProjectFileSidecarLock.DEFAULT_TIMEOUT)) {

            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                    new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                            request.user(),
                            request.projectId(),
                            projectRoot,
                            request.taskId(),
                            request.workerId(),
                            sortedItems
                    );

            return executor.executeWriteInTransaction(spec);
        } catch (TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Timed out waiting for multi-file sidecar locks", e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "I/O error during multi-file sidecar locks", e);
        }
    }
}
