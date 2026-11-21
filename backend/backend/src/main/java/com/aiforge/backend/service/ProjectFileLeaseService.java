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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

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
     * Detects whether the host runtime operating system uses a case-insensitive filesystem (e.g. Windows).
     * On case-sensitive systems (Linux/POSIX), lowercasing must NOT be applied to avoid collapsing distinct files.
     */
    public static boolean isCaseInsensitiveFileSystem() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win");
    }

    /**
     * Canonicalizes and validates a project-relative file path with optional case folding.
     * Rejects directory traversal ('..'), absolute paths, drive letters.
     * Standardizes forward slashes and trims whitespace.
     */
    public static String canonicalizePath(String rawPath, boolean caseInsensitive) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }

        String normalized = rawPath.replace('\\', '/').trim();

        if (normalized.contains("..")) {
            throw new IllegalArgumentException("Path traversal ('..') is strictly prohibited: " + rawPath);
        }

        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1).trim();
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1).trim();
        }

        normalized = normalized.replaceAll("/+", "/");

        if (normalized.contains(":") || normalized.isEmpty()) {
            throw new IllegalArgumentException("Invalid canonical file path: " + rawPath);
        }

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
        try {
            Instant dbTime = leaseRepository.getPostgresClockTimestamp();
            if (dbTime != null) {
                return dbTime;
            }
        } catch (Exception e) {
            log.debug("Falling back to JVM clock: {}", e.getMessage());
        }
        return Instant.now();
    }

    private void trySetLockTimeout() {
        try {
            leaseRepository.setLockTimeout();
        } catch (Exception e) {
            log.debug("Failed setting DB lock timeout: {}", e.getMessage());
        }
    }

    /**
     * Verifies project ownership, task ownership, task status, and worker active lease.
     * Uses the exact scoped lookup findByTaskIdAndUser_IdAndProject_Id as the primary authorization lookup.
     */
    public Project verifyAccessAndTaskLease(
            User user,
            Long projectId,
            String taskId,
            String workerId
    ) {
        Project project = projectRepository.findByIdAndUserEmail(projectId, user.getEmail())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Project not found or not owned by user: " + projectId
                ));

        // Primary authorization lookup: exact triple (taskId + userId + projectId)
        Optional<AgentTask> scopedTaskOpt = taskRepository.findByTaskIdAndUser_IdAndProject_Id(
                taskId,
                user.getId(),
                projectId
        );

        AgentTask task;
        if (scopedTaskOpt.isPresent()) {
            task = scopedTaskOpt.get();
        } else {
            // Safe fallback lookup solely to distinguish rejection reason (never to authorize)
            AgentTask fallbackTask = taskRepository.findByTaskIdAndUser_Id(taskId, user.getId())
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Task not found for authenticated user: " + taskId
                    ));

            if (fallbackTask.getProject() == null) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Task '" + taskId + "' is not associated with any project. File lease operations require a project-scoped task."
                );
            }

            if (!fallbackTask.getProject().getId().equals(projectId)) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "Task '" + taskId + "' belongs to project '" + fallbackTask.getProject().getId() + "', not requested project '" + projectId + "'."
                );
            }

            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Task '" + taskId + "' is not authorized for project '" + projectId + "'."
            );
        }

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

        Instant now = getCurrentTime();
        if (task.getLeaseExpiresAt() == null || !task.getLeaseExpiresAt().isAfter(now)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Worker lease on task '" + taskId + "' has expired or is inactive"
            );
        }

        return project;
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

        Project project = verifyAccessAndTaskLease(user, projectId, request.taskId(), request.workerId());
        int durationSeconds = resolveDuration(request.leaseDurationSeconds());

        // Sort deterministically to prevent deadlocks across concurrent batches
        List<String> sortedCanonicalPaths = request.paths().stream()
                .map(ProjectFileLeaseService::canonicalizePath)
                .distinct()
                .sorted()
                .toList();

        trySetLockTimeout();

        List<FileLeaseDto> acquired = new ArrayList<>();

        for (String canonicalPath : sortedCanonicalPaths) {
            // Atomic placeholder creation via INSERT ... ON CONFLICT DO NOTHING.
            // PostgreSQL handles uniqueness conflicts natively. Unexpected database errors are never swallowed.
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

            // Read fresh clock_timestamp() AFTER acquiring the row lock
            Instant now = getCurrentTime();

            boolean isActive = ProjectFileLease.STATE_HELD.equals(lease.getState())
                    && lease.getLeaseExpiresAt() != null
                    && lease.getLeaseExpiresAt().isAfter(now);

            if (isActive) {
                if (request.taskId().equals(lease.getTaskId()) && request.workerId().equals(lease.getWorkerId())) {
                    // Same owner: retain existing fencing token (idempotent reacquisition)
                    lease.setLeaseExpiresAt(now.plusSeconds(durationSeconds));
                    lease.setUpdatedAt(now);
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
                lease.setAcquiredAt(now);
                lease.setLeaseExpiresAt(now.plusSeconds(durationSeconds));
                lease.setUpdatedAt(now);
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

        verifyAccessAndTaskLease(user, projectId, request.taskId(), request.workerId());
        int durationSeconds = resolveDuration(request.leaseDurationSeconds());

        // Sort deterministically by canonical path
        List<FileLeaseTokenItem> sortedItems = request.leases().stream()
                .sorted(Comparator.comparing(item -> canonicalizePath(item.path())))
                .toList();

        trySetLockTimeout();

        List<FileLeaseDto> renewed = new ArrayList<>();

        for (FileLeaseTokenItem item : sortedItems) {
            String canonicalPath = canonicalizePath(item.path());

            ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, canonicalPath)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Lease row does not exist for path: " + canonicalPath
                    ));

            // Read fresh clock_timestamp() after acquiring lock
            Instant now = getCurrentTime();

            boolean isActive = ProjectFileLease.STATE_HELD.equals(lease.getState())
                    && lease.getLeaseExpiresAt() != null
                    && lease.getLeaseExpiresAt().isAfter(now);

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
            lease.setLeaseExpiresAt(now.plusSeconds(durationSeconds));
            lease.setUpdatedAt(now);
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

        verifyAccessAndTaskLease(user, projectId, request.taskId(), request.workerId());

        List<FileLeaseTokenItem> sortedItems = request.leases().stream()
                .sorted(Comparator.comparing(item -> canonicalizePath(item.path())))
                .toList();

        trySetLockTimeout();

        List<FileLeaseDto> released = new ArrayList<>();

        for (FileLeaseTokenItem item : sortedItems) {
            String canonicalPath = canonicalizePath(item.path());

            ProjectFileLease lease = leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, canonicalPath)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "Lease row does not exist for path: " + canonicalPath
                    ));

            Instant now = getCurrentTime();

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
            lease.setUpdatedAt(now);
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
}
