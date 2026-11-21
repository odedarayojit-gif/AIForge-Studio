package com.aiforge.backend.exception;

import java.time.Instant;

public class FileLeaseConflictException extends RuntimeException {

    private final String conflictPath;
    private final String activeTaskId;
    private final String activeWorkerId;
    private final Instant leaseExpiresAt;

    public FileLeaseConflictException(
            String conflictPath,
            String activeTaskId,
            String activeWorkerId,
            Instant leaseExpiresAt
    ) {
        super(String.format(
                "File lease conflict for path '%s': currently held by taskId='%s', workerId='%s', expiresAt='%s'",
                conflictPath,
                activeTaskId,
                activeWorkerId,
                leaseExpiresAt
        ));
        this.conflictPath = conflictPath;
        this.activeTaskId = activeTaskId;
        this.activeWorkerId = activeWorkerId;
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public FileLeaseConflictException(String message) {
        super(message);
        this.conflictPath = null;
        this.activeTaskId = null;
        this.activeWorkerId = null;
        this.leaseExpiresAt = null;
    }

    public String getConflictPath() {
        return conflictPath;
    }

    public String getActiveTaskId() {
        return activeTaskId;
    }

    public String getActiveWorkerId() {
        return activeWorkerId;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }
}
