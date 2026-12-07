package com.aiforge.backend.repository;

import com.aiforge.backend.entity.ProjectFileLease;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.transaction.annotation.Transactional;

public interface ProjectFileLeaseRepository
        extends JpaRepository<ProjectFileLease, Long> {

    @Transactional
    @Modifying
    @Query(value = "SET LOCAL lock_timeout = '3000ms'", nativeQuery = true)
    void setLockTimeout();

    @Transactional
    @Modifying
    @Query(value = """
            INSERT INTO project_file_leases (
                project_id, canonical_relative_path, task_id, worker_id,
                fencing_token, state, acquired_at, lease_expires_at, created_at, updated_at
            ) VALUES (
                :projectId, :canonicalPath, '', '', 0, 'RELEASED',
                NOW(), NOW(), NOW(), NOW()
            ) ON CONFLICT (project_id, canonical_relative_path) DO NOTHING
            """, nativeQuery = true)
    int insertEmptyRowIfMissing(
            @Param("projectId") Long projectId,
            @Param("canonicalPath") String canonicalPath
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT l FROM ProjectFileLease l
            WHERE l.project.id = :projectId
              AND l.canonicalRelativePath = :canonicalPath
            """)
    Optional<ProjectFileLease> findByProjectIdAndCanonicalPathForUpdate(
            @Param("projectId") Long projectId,
            @Param("canonicalPath") String canonicalPath
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT l FROM ProjectFileLease l
            WHERE l.project.id = :projectId
              AND l.taskId = :taskId
              AND l.state = 'HELD'
            ORDER BY l.canonicalRelativePath ASC
            """)
    List<ProjectFileLease> findHeldByProjectIdAndTaskIdForUpdate(
            @Param("projectId") Long projectId,
            @Param("taskId") String taskId
    );

    @Query(value = "SELECT clock_timestamp()", nativeQuery = true)
    Instant getPostgresClockTimestamp();

    Optional<ProjectFileLease> findByProjectIdAndCanonicalRelativePath(
            Long projectId,
            String canonicalRelativePath
    );

    List<ProjectFileLease> findByProjectIdAndTaskId(
            Long projectId,
            String taskId
    );

    List<ProjectFileLease> findByTaskIdAndWorkerId(
            String taskId,
            String workerId
    );

    List<ProjectFileLease> findByTaskId(String taskId);

    @Query("""
            SELECT l FROM ProjectFileLease l
            WHERE l.project.id = :projectId
              AND l.state = 'HELD'
              AND l.leaseExpiresAt > :now
            """)
    List<ProjectFileLease> findActiveHeldLeasesByProjectId(
            @Param("projectId") Long projectId,
            @Param("now") Instant now
    );

    // =========================================================================
    // RETENTION ENFORCEMENT: DELETION METHODS ARE STRICTLY PROHIBITED
    // =========================================================================

    @Override
    default void delete(ProjectFileLease entity) {
        throw new UnsupportedOperationException("Deleting project file leases is prohibited. Leases must be transitioned to RELEASED.");
    }

    @Override
    default void deleteById(Long id) {
        throw new UnsupportedOperationException("Deleting project file leases is prohibited. Leases must be transitioned to RELEASED.");
    }

    @Override
    default void deleteAll() {
        throw new UnsupportedOperationException("Deleting project file leases is prohibited.");
    }

    @Override
    default void deleteAll(Iterable<? extends ProjectFileLease> entities) {
        throw new UnsupportedOperationException("Deleting project file leases is prohibited.");
    }

    @Override
    default void deleteAllById(Iterable<? extends Long> ids) {
        throw new UnsupportedOperationException("Deleting project file leases is prohibited.");
    }

    @Override
    default void deleteAllInBatch() {
        throw new UnsupportedOperationException("Deleting project file leases in batch is prohibited.");
    }

    @Override
    default void deleteAllInBatch(Iterable<ProjectFileLease> entities) {
        throw new UnsupportedOperationException("Deleting project file leases in batch is prohibited.");
    }

    @Override
    default void deleteAllByIdInBatch(Iterable<Long> ids) {
        throw new UnsupportedOperationException("Deleting project file leases in batch is prohibited.");
    }

    @Override
    default void deleteInBatch(Iterable<ProjectFileLease> entities) {
        throw new UnsupportedOperationException("Deleting project file leases in batch is prohibited.");
    }
}
