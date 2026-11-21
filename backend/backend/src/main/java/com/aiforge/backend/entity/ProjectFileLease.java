package com.aiforge.backend.entity;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(
        name = "project_file_leases",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_project_file_lease",
                        columnNames = {
                                "project_id",
                                "canonical_relative_path"
                        }
                )
        },
        indexes = {
                @Index(
                        name = "idx_file_lease_project_path",
                        columnList = "project_id,canonical_relative_path"
                ),
                @Index(
                        name = "idx_file_lease_task_worker",
                        columnList = "task_id,worker_id"
                ),
                @Index(
                        name = "idx_file_lease_expires_state",
                        columnList = "lease_expires_at,state"
                )
        }
)
public class ProjectFileLease {

    public static final String STATE_HELD = "HELD";
    public static final String STATE_RELEASED = "RELEASED";
    public static final String STATE_REVOKED = "REVOKED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "project_id", nullable = false)
    private Project project;

    @Column(
            name = "canonical_relative_path",
            nullable = false,
            length = 1000
    )
    private String canonicalRelativePath;

    @Column(
            name = "task_id",
            nullable = false,
            length = 64
    )
    private String taskId;

    @Column(
            name = "worker_id",
            nullable = false,
            length = 100
    )
    private String workerId;

    @Column(
            name = "fencing_token",
            nullable = false
    )
    private long fencingToken;

    @Column(
            name = "state",
            nullable = false,
            length = 32
    )
    private String state;

    @Column(name = "acquired_at")
    private Instant acquiredAt;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "last_write_at")
    private Instant lastWriteAt;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    @Column(
            name = "updated_at",
            nullable = false
    )
    private Instant updatedAt;

    public ProjectFileLease() {
    }

    public ProjectFileLease(
            Project project,
            String canonicalRelativePath,
            String taskId,
            String workerId,
            long fencingToken,
            String state,
            Instant acquiredAt,
            Instant leaseExpiresAt,
            Instant createdAt,
            Instant updatedAt
    ) {
        this.project = project;
        this.canonicalRelativePath = canonicalRelativePath;
        this.taskId = taskId;
        this.workerId = workerId;
        this.fencingToken = fencingToken;
        this.state = state;
        this.acquiredAt = acquiredAt;
        this.leaseExpiresAt = leaseExpiresAt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Project getProject() {
        return project;
    }

    public void setProject(Project project) {
        this.project = project;
    }

    public String getCanonicalRelativePath() {
        return canonicalRelativePath;
    }

    public void setCanonicalRelativePath(String canonicalRelativePath) {
        this.canonicalRelativePath = canonicalRelativePath;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public long getFencingToken() {
        return fencingToken;
    }

    public void setFencingToken(long fencingToken) {
        this.fencingToken = fencingToken;
    }

    public String getState() {
        return state;
    }

    public void setState(String state) {
        this.state = state;
    }

    public Instant getAcquiredAt() {
        return acquiredAt;
    }

    public void setAcquiredAt(Instant acquiredAt) {
        this.acquiredAt = acquiredAt;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public Instant getLastWriteAt() {
        return lastWriteAt;
    }

    public void setLastWriteAt(Instant lastWriteAt) {
        this.lastWriteAt = lastWriteAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
