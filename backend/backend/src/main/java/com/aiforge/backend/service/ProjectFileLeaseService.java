package com.aiforge.backend.service;

import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.FileLeaseConflictException;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import com.aiforge.backend.repository.ProjectRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.text.Normalizer;
import java.time.Instant;
import java.util.*;

@Service
public class ProjectFileLeaseService {

    private static final Logger log = LoggerFactory.getLogger(ProjectFileLeaseService.class);

    public static final int MAX_BATCH_FILES = 50;
    public static final int DEFAULT_LEASE_DURATION_SECONDS = 60;
    public static final int MIN_LEASE_DURATION_SECONDS = 5;
    public static final int MAX_LEASE_DURATION_SECONDS = 600;

    /**
     * Strictly active task statuses permitted to perform file lease operations.
     * Only actively executing ("running") tasks held by a leased worker may acquire, renew or release leases.
     * Queued, paused, waiting_user, and terminal statuses are strictly forbidden.
     */
    private static final Set<String> ELIGIBLE_TASK_STATUSES = Set.of(
            "running"
    );

    private final ProjectFileLeaseRepository leaseRepository;
    private final ProjectRepository projectRepository;
    private final AgentTaskRepository taskRepository;

    public ProjectFileLeaseService(
            ProjectFileLeaseRepository leaseRepository,
            ProjectRepository projectRepository,
            AgentTaskRepository taskRepository
    ) {
        this.leaseRepository = leaseRepository;
        this.projectRepository = projectRepository;
        this.taskRepository = taskRepository;
    }

    /**
     * Detects whether the host runtime operating system uses a case-insensitive filesystem (e.g. Windows, macOS).
     * On case-sensitive systems (Linux/POSIX), lowercasing must NOT be applied to avoid collapsing distinct files.
     */
    public static boolean isCaseInsensitiveFileSystem() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win") || os.contains("mac");
    }

    /**
     * Canonicalizes and validates a project-relative file path with optional case folding.
     * Rejects absolute or rooted paths, drive letters, path traversal ('..'), and empty/dot paths.
     * Standardizes forward slashes and trims whitespace.
     */
    public static String canonicalizePath(String rawPath, boolean caseInsensitive) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }

        String trimmed = rawPath.trim();

        // Reject absolute or rooted paths BEFORE removing or normalizing leading separators
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) {
            throw new IllegalArgumentException("Absolute or rooted paths are strictly prohibited: " + rawPath);
        }

        // Reject Windows drive-letter paths (e.g. C:\..., C:/..., c:...)
        if (trimmed.length() >= 2 && Character.isLetter(trimmed.charAt(0)) && trimmed.charAt(1) == ':') {
            throw new IllegalArgumentException("Drive-letter absolute or relative paths are strictly prohibited: " + rawPath);
        }

        String normalized = trimmed.replace('\\', '/');

        if (normalized.contains("..")) {
            throw new IllegalArgumentException("Path traversal ('..') is strictly prohibited: " + rawPath);
        }

        // Strip leading "./" only - never strip "/"
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2).trim();
        }

        // Guard against absolute/rooted or drive paths disguised behind leading "./" (e.g. ".//etc/passwd", ".\\C:\...")
        if (normalized.startsWith("/")) {
            throw new IllegalArgumentException("Absolute or rooted paths are strictly prohibited: " + rawPath);
        }
        if (normalized.length() >= 2 && Character.isLetter(normalized.charAt(0)) && normalized.charAt(1) == ':') {
            throw new IllegalArgumentException("Drive-letter absolute or relative paths are strictly prohibited: " + rawPath);
        }

        while (normalized.endsWith("/.") || normalized.endsWith("/")) {
            if (normalized.endsWith("/.")) {
                normalized = normalized.substring(0, normalized.length() - 2).trim();
            } else {
                normalized = normalized.substring(0, normalized.length() - 1).trim();
            }
        }

        normalized = normalized.replaceAll("/+", "/");

        while (normalized.contains("/./")) {
            normalized = normalized.replace("/./", "/");
        }

        if (normalized.contains(":") || normalized.isEmpty() || normalized.equals(".")) {
            throw new IllegalArgumentException("Invalid canonical file path: " + rawPath);
        }

        normalized = Normalizer.normalize(normalized, Normalizer.Form.NFC);

        return caseInsensitive ? normalized.toLowerCase(Locale.ROOT) : normalized;
    }

    public static String canonicalizePath(String rawPath) {
        return canonicalizePath(rawPath, isCaseInsensitiveFileSystem());
    }

    private int resolveDuration(Integer requestedDuration) {
        if (requestedDuration == null) {
            return DEFAULT_LEASE_DURATION_SECONDS;
        }
        return Math.max(MIN_LEASE_DURATION_SECONDS, Math.min(MAX_LEASE_DURATION_SECONDS, requestedDuration));
    }

    public Instant getCurrentTime() {
        Instant dbTime;
        try {
            dbTime = leaseRepository.getPostgresClockTimestamp();
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Failed to query PostgreSQL clock_timestamp(). Database time is required for file lease operations.",
                    e
            );
        }
        if (dbTime == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "PostgreSQL clock_timestamp() returned null. Database time is required for file lease operations."
            );
        }
        return dbTime;
    }

    void trySetLockTimeout() {
        try {
            leaseRepository.setLockTimeout();
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Failed to set database lock timeout for file lease operation",
                    e
            );
        }
    }

    /**
     * Verifies project ownership, task ownership, task status, and worker active lease while acquiring a pessimistic
     * row lock on the AgentTask row.
     * Uses the exact scoped lookup findByTaskIdAndUser_IdAndProject_IdForUpdate as the primary authorization and lock lookup.
     */
    public AgentTask verifyAccessAndTaskLease(
            User user,
            Long projectId,
            String taskId,
            String workerId
    ) {
        // Step 2: Ensure lock timeout is configured before any row lock
        trySetLockTimeout();

        // Step 3: Project/user authorization read
        Project project = projectRepository.findByIdAndUserEmail(projectId, user.getEmail())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Project not found or not owned by user: " + projectId
                ));

        // Step 4: Primary authorization and pessimistic row lock: exact triple (taskId + userId + projectId) with FOR UPDATE
        AgentTask task = taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate(
                taskId,
                user.getId(),
                projectId
        ).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Task '" + taskId + "' is not associated with project '" + projectId + "' or not found for authenticated user."
        ));

        String status = task.getStatus();
        if (status == null || !ELIGIBLE_TASK_STATUSES.contains(status.toLowerCase(Locale.ROOT))) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Task '" + taskId + "' with status '" + status + "' is not eligible for file lease operations. " +
                    "Paused, waiting_user, and terminal tasks are strictly forbidden from acquiring or modifying file leases."
            );
        }

        // Verify task and project association
        if (!project.getUserEmail().equalsIgnoreCase(user.getEmail()) || !task.getUser().getId().equals(user.getId())) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Task '" + taskId + "' is not associated with the user of project '" + projectId + "'"
            );
        }

        if (task.getWorkerId() == null || !task.getWorkerId().equals(workerId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Worker '" + workerId + "' does not match assigned worker for task '" + taskId + "'"
            );
        }

        // Step 5: PostgreSQL clock lookup and initial task lease validation while holding task row lock
        Instant now = getCurrentTime();
        if (task.getLeaseExpiresAt() == null || !task.getLeaseExpiresAt().isAfter(now)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Worker lease on task '" + taskId + "' has expired or is inactive"
            );
        }

        return task;
    }

    /**
     * Transactional, all-or-nothing acquisition of file leases.
     * Paths are sorted in natural deterministic order to avoid deadlocks.
     * All operations and lock_timeout execute within the same transaction.
     */
    @Transactional(timeout = 5)
    public FileLeaseResponse acquireLeases(
            User user,
            Long projectId,
            FileLeaseAcquireRequest request
    ) {
        if (request.paths() == null || request.paths().isEmpty()) {
            throw new IllegalArgumentException("Paths list must not be empty");
        }
        if (request.paths().size() > MAX_BATCH_FILES) {
            throw new IllegalArgumentException("Exceeded maximum batch size of " + MAX_BATCH_FILES + " files");
        }

        // Lock order:
        // 1. Transaction active (@Transactional)
        // 2. Lock timeout set in verifyAccessAndTaskLease
        // 3. Project read in verifyAccessAndTaskLease
        // 4. Scoped AgentTask SELECT ... FOR UPDATE locked in verifyAccessAndTaskLease
        // 5. Initial PostgreSQL clock & task lease validation in verifyAccessAndTaskLease
        AgentTask task = verifyAccessAndTaskLease(user, projectId, request.taskId(), request.workerId());
        Project project = task.getProject();
        int durationSeconds = resolveDuration(request.leaseDurationSeconds());

        // Sort deterministically to prevent deadlocks across concurrent batches
        List<String> sortedCanonicalPaths = request.paths().stream()
                .map(ProjectFileLeaseService::canonicalizePath)
                .distinct()
                .sorted()
                .toList();

        // 6. ProjectFileLease rows locked in existing sorted canonical-path order
        List<ProjectFileLease> lockedLeases = new ArrayList<>();
        for (String canonicalPath : sortedCanonicalPaths) {
            // Atomic placeholder creation via INSERT ... ON CONFLICT DO NOTHING.
            leaseRepository.insertEmptyRowIfMissing(projectId, canonicalPath);

            // Acquire row lock
            ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, canonicalPath)
                    .orElseGet(() -> {
                        Instant initNow = getCurrentTime();
                        ProjectFileLease newRow = new ProjectFileLease(
                                project,
                                canonicalPath,
                                "",
                                "",
                                0,
                                ProjectFileLease.STATE_RELEASED,
                                initNow,
                                initNow,
                                initNow,
                                initNow
                        );
                        return leaseRepository.saveAndFlush(newRow);
                    });
            lockedLeases.add(lease);
        }

        // Re-check task lease expiry after acquiring all file-lease row locks using fresh PostgreSQL time
        Instant freshNow = getCurrentTime();
        if (task.getLeaseExpiresAt() == null || !task.getLeaseExpiresAt().isAfter(freshNow)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Worker lease on task '" + task.getTaskId() + "' has expired or is inactive"
            );
        }

        // 7. Perform lease mutations
        List<FileLeaseDto> acquired = new ArrayList<>();
        for (ProjectFileLease lease : lockedLeases) {
            String canonicalPath = lease.getCanonicalRelativePath();
            boolean isActive = ProjectFileLease.STATE_HELD.equals(lease.getState())
                    && lease.getLeaseExpiresAt() != null
                    && lease.getLeaseExpiresAt().isAfter(freshNow);

            if (isActive) {
                if (request.taskId().equals(lease.getTaskId()) && request.workerId().equals(lease.getWorkerId())) {
                    // Same owner: retain existing fencing token (idempotent reacquisition)
                    lease.setLeaseExpiresAt(freshNow.plusSeconds(durationSeconds));
                    lease.setUpdatedAt(freshNow);
                    ProjectFileLease saved = leaseRepository.save(lease);

                    acquired.add(new FileLeaseDto(
                            saved.getCanonicalRelativePath(),
                            saved.getFencingToken(),
                            saved.getState(),
                            saved.getAcquiredAt(),
                            saved.getLeaseExpiresAt()
                    ));
                } else {
                    // Held by different task/worker -> all-or-nothing conflict!
                    throw new FileLeaseConflictException(
                            canonicalPath,
                            lease.getTaskId(),
                            lease.getWorkerId(),
                            lease.getLeaseExpiresAt()
                    );
                }
            } else {
                // Released or expired -> increment fencing token! First acquisition starts at token 1
                long nextToken = lease.getFencingToken() + 1;
                lease.setTaskId(request.taskId());
                lease.setWorkerId(request.workerId());
                lease.setFencingToken(nextToken);
                lease.setState(ProjectFileLease.STATE_HELD);
                lease.setAcquiredAt(freshNow);
                lease.setLeaseExpiresAt(freshNow.plusSeconds(durationSeconds));
                lease.setUpdatedAt(freshNow);
                ProjectFileLease saved = leaseRepository.save(lease);

                acquired.add(new FileLeaseDto(
                        saved.getCanonicalRelativePath(),
                        saved.getFencingToken(),
                        saved.getState(),
                        saved.getAcquiredAt(),
                        saved.getLeaseExpiresAt()
                ));
            }
        }

        return new FileLeaseResponse(
                true,
                acquired,
                "Successfully acquired " + acquired.size() + " file lease(s)"
        );
    }

    /**
     * Transactional renewal of active file leases.
     * Requires exact projectId + canonicalPath + taskId + workerId + fencingToken.
     * Preserves the existing fencing token.
     */
    @Transactional(timeout = 5)
    public FileLeaseResponse renewLeases(
            User user,
            Long projectId,
            FileLeaseRenewRequest request
    ) {
        if (request.leases() == null || request.leases().isEmpty()) {
            throw new IllegalArgumentException("Leases list must not be empty");
        }
        if (request.leases().size() > MAX_BATCH_FILES) {
            throw new IllegalArgumentException("Exceeded maximum batch size of " + MAX_BATCH_FILES + " files");
        }

        // Lock order: 1. Tx active, 2. Lock timeout set, 3. Project read, 4. Scoped AgentTask row lock, 5. Task lease validation
        AgentTask task = verifyAccessAndTaskLease(user, projectId, request.taskId(), request.workerId());
        int durationSeconds = resolveDuration(request.leaseDurationSeconds());

        // Sort deterministically by canonical path
        List<FileLeaseTokenItem> sortedItems = request.leases().stream()
                .sorted(Comparator.comparing(item -> canonicalizePath(item.path())))
                .toList();

        // 6. ProjectFileLease rows locked in existing sorted canonical-path order
        List<Map.Entry<FileLeaseTokenItem, ProjectFileLease>> lockedPairs = new ArrayList<>();
        for (FileLeaseTokenItem item : sortedItems) {
            String canonicalPath = canonicalizePath(item.path());

            ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, canonicalPath)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Lease row does not exist for path: " + canonicalPath
                    ));
            lockedPairs.add(Map.entry(item, lease));
        }

        // Re-check task lease expiry after acquiring all file-lease row locks using fresh PostgreSQL time
        Instant freshNow = getCurrentTime();
        if (task.getLeaseExpiresAt() == null || !task.getLeaseExpiresAt().isAfter(freshNow)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Worker lease on task '" + task.getTaskId() + "' has expired or is inactive"
            );
        }

        // 7. Perform lease renewal mutations
        List<FileLeaseDto> renewed = new ArrayList<>();
        for (Map.Entry<FileLeaseTokenItem, ProjectFileLease> pair : lockedPairs) {
            FileLeaseTokenItem item = pair.getKey();
            ProjectFileLease lease = pair.getValue();
            String canonicalPath = lease.getCanonicalRelativePath();

            boolean isActive = ProjectFileLease.STATE_HELD.equals(lease.getState())
                    && lease.getLeaseExpiresAt() != null
                    && lease.getLeaseExpiresAt().isAfter(freshNow);

            if (!isActive) {
                throw new FileLeaseConflictException(
                        "Cannot renew expired or released lease for path '" + canonicalPath +
                        "'. Lease must be reacquired."
                );
            }

            if (!request.taskId().equals(lease.getTaskId()) || !request.workerId().equals(lease.getWorkerId())) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Ownership mismatch for path '" + canonicalPath + "'"
                );
            }

            if (lease.getFencingToken() != item.fencingToken()) {
                throw new FileLeaseConflictException(
                        "Stale fencing token " + item.fencingToken() + " for path '" + canonicalPath +
                        "', current token is " + lease.getFencingToken()
                );
            }

            // Renewal retains fencing token
            lease.setLeaseExpiresAt(freshNow.plusSeconds(durationSeconds));
            lease.setUpdatedAt(freshNow);
            ProjectFileLease saved = leaseRepository.save(lease);

            renewed.add(new FileLeaseDto(
                    saved.getCanonicalRelativePath(),
                    saved.getFencingToken(),
                    saved.getState(),
                    saved.getAcquiredAt(),
                    saved.getLeaseExpiresAt()
            ));
        }

        return new FileLeaseResponse(
                true,
                renewed,
                "Successfully renewed " + renewed.size() + " file lease(s)"
        );
    }

    /**
     * Transactional release of file leases.
     * Requires exact projectId + canonicalPath + taskId + workerId + fencingToken.
     * Marks row as RELEASED. Rows are NEVER deleted.
     */
    @Transactional(timeout = 5)
    public FileLeaseResponse releaseLeases(
            User user,
            Long projectId,
            FileLeaseReleaseRequest request
    ) {
        if (request.leases() == null || request.leases().isEmpty()) {
            throw new IllegalArgumentException("Leases list must not be empty");
        }
        if (request.leases().size() > MAX_BATCH_FILES) {
            throw new IllegalArgumentException("Exceeded maximum batch size of " + MAX_BATCH_FILES + " files");
        }

        // Lock order: 1. Tx active, 2. Lock timeout set, 3. Project read, 4. Scoped AgentTask row lock, 5. Task lease validation
        AgentTask task = verifyAccessAndTaskLease(user, projectId, request.taskId(), request.workerId());

        List<FileLeaseTokenItem> sortedItems = request.leases().stream()
                .sorted(Comparator.comparing(item -> canonicalizePath(item.path())))
                .toList();

        // 6. ProjectFileLease rows locked in existing sorted canonical-path order
        List<Map.Entry<FileLeaseTokenItem, ProjectFileLease>> lockedPairs = new ArrayList<>();
        for (FileLeaseTokenItem item : sortedItems) {
            String canonicalPath = canonicalizePath(item.path());

            ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, canonicalPath)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Lease row does not exist for path: " + canonicalPath
                    ));
            lockedPairs.add(Map.entry(item, lease));
        }

        // Re-check task lease expiry after acquiring all file-lease row locks using fresh PostgreSQL time
        Instant freshNow = getCurrentTime();
        if (task.getLeaseExpiresAt() == null || !task.getLeaseExpiresAt().isAfter(freshNow)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Worker lease on task '" + task.getTaskId() + "' has expired or is inactive"
            );
        }

        // 7. Perform lease release mutations
        List<FileLeaseDto> released = new ArrayList<>();
        for (Map.Entry<FileLeaseTokenItem, ProjectFileLease> pair : lockedPairs) {
            FileLeaseTokenItem item = pair.getKey();
            ProjectFileLease lease = pair.getValue();
            String canonicalPath = lease.getCanonicalRelativePath();

            if (!request.taskId().equals(lease.getTaskId()) || !request.workerId().equals(lease.getWorkerId())) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Ownership mismatch for path '" + canonicalPath + "'"
                );
            }

            if (lease.getFencingToken() != item.fencingToken()) {
                throw new FileLeaseConflictException(
                        "Cannot release path '" + canonicalPath + "' with stale fencing token " +
                        item.fencingToken() + "; current token is " + lease.getFencingToken()
                );
            }

            // Release marks state as RELEASED. Fencing token is preserved. Row is never deleted.
            lease.setState(ProjectFileLease.STATE_RELEASED);
            lease.setUpdatedAt(freshNow);
            ProjectFileLease saved = leaseRepository.save(lease);

            released.add(new FileLeaseDto(
                    saved.getCanonicalRelativePath(),
                    saved.getFencingToken(),
                    saved.getState(),
                    saved.getAcquiredAt(),
                    saved.getLeaseExpiresAt()
            ));
        }

        return new FileLeaseResponse(
                true,
                released,
                "Successfully released " + released.size() + " file lease(s)"
        );
    }

    /**
     * Internal transactional cleanup primitive for releasing every HELD file lease
     * belonging to a specific project and task.
     *
     * <p><b>Mandatory Precondition:</b> The caller MUST already hold the corresponding
     * AgentTask pessimistic row lock within the current active transaction, and must have
     * configured the transaction's lock timeout before acquiring that task lock.</p>
     *
     * <p>This method runs with {@code Propagation.MANDATORY} and will fail immediately if called
     * without an existing transaction. It does NOT acquire or re-lock the AgentTask row, and
     * does NOT call {@code verifyAccessAndTaskLease()} because cleanup may occur after task expiry,
     * cancellation, or worker ownership removal.</p>
     *
     * <p>Matching file-lease rows are locked in deterministic canonical relative path order
     * (ASC) via {@link ProjectFileLeaseRepository#findHeldByProjectIdAndTaskIdForUpdate(Long, String)}.
     * A fresh PostgreSQL clock timestamp is queried after locking all rows (failing closed if unavailable).
     * Each HELD lease is updated to {@code STATE_RELEASED} with {@code updatedAt = freshNow}.
     * Fencing tokens are strictly preserved.</p>
     *
     * @param projectId project ID
     * @param taskId    agent task ID
     * @return the number of HELD file lease rows released
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int releaseHeldTaskLeases(Long projectId, String taskId) {
        if (projectId == null || taskId == null || taskId.isBlank()) {
            return 0;
        }

        // 1. Lock all matching HELD file-lease rows in deterministic canonical path order (ASC)
        List<ProjectFileLease> heldLeases = leaseRepository.findHeldByProjectIdAndTaskIdForUpdate(projectId, taskId);
        if (heldLeases.isEmpty()) {
            return 0;
        }

        // 2. Obtain fresh PostgreSQL timestamp after acquiring all file-lease row locks.
        // Fails closed with ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE) if unavailable.
        Instant freshNow = getCurrentTime();

        // 3. Release each HELD lease using existing release semantics
        for (ProjectFileLease lease : heldLeases) {
            lease.setState(ProjectFileLease.STATE_RELEASED);
            lease.setUpdatedAt(freshNow);
            leaseRepository.save(lease);
        }

        return heldLeases.size();
    }

    /**
     * Alias for {@link #releaseHeldTaskLeases(Long, String)}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int cleanupTaskFileLeases(Long projectId, String taskId) {
        return releaseHeldTaskLeases(projectId, taskId);
    }

    /**
     * Returns true if this task still holds a file lease or if another task holds
     * an unexpired HELD lease in the project.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasConflictingFileLease(Long projectId, String taskId, Instant now) {
        if (projectId == null) {
            return false;
        }
        if (taskId != null && !taskId.isBlank()
                && !leaseRepository.findHeldByProjectIdAndTaskIdForUpdate(projectId, taskId).isEmpty()) {
            return true;
        }
        Instant checkTime = now != null ? now : getCurrentTime();
        return !leaseRepository.findActiveHeldLeasesByProjectId(projectId, checkTime).isEmpty();
    }
}
