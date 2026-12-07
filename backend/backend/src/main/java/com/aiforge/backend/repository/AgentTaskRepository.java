
package com.aiforge.backend.repository;

import com.aiforge.backend.entity.AgentTask;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AgentTaskRepository
        extends JpaRepository<AgentTask, String> {

    Optional<AgentTask> findByTaskIdAndUser_Id(
            String taskId,
            Long userId
    );

    Optional<AgentTask> findByTaskIdAndUser_IdAndProject_Id(
            String taskId,
            Long userId,
            Long projectId
    );

    Optional<AgentTask>
    findFirstByUser_IdAndStatusInOrderByCreatedAtDesc(
            Long userId,
            Collection<String> statuses
    );

    List<AgentTask> findAllByUser_IdAndStatusInOrderByCreatedAtDesc(
            Long userId,
            Collection<String> statuses
    );

    List<AgentTask> findTop25ByUser_IdOrderByCreatedAtDesc(
            Long userId
    );

    // LOCK THE CLAIMABLE TASK WHILE A WORKER ACQUIRES ITS LEASE

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        select task
        from AgentTask task
        where task.user.id = :userId
          and task.status in :statuses
          and (
                task.workerId is null
                or task.leaseExpiresAt is null
                or task.leaseExpiresAt <= :now
                or task.workerId = :workerId
          )
        order by task.createdAt asc
        """)
    List<AgentTask> findClaimableTasksForUpdate(
            @Param("userId") Long userId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") Instant now,
            @Param("workerId") String workerId,
            Pageable pageable
    );
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        select task
        from AgentTask task
        where task.taskId = :taskId
          and task.user.id = :userId
        """)
    Optional<AgentTask> findByTaskIdAndUserForUpdate(
            @Param("taskId") String taskId,
            @Param("userId") Long userId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        select task
        from AgentTask task
        where task.taskId = :taskId
          and task.user.id = :userId
          and task.project.id = :projectId
        """)
    Optional<AgentTask> findByTaskIdAndUser_IdAndProject_IdForUpdate(
            @Param("taskId") String taskId,
            @Param("userId") Long userId,
            @Param("projectId") Long projectId
    );

    List<AgentTask> findAllByStatusOrderByCreatedAtAsc(String status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select task from AgentTask task where task.taskId = :taskId")
    Optional<AgentTask> findByTaskIdForUpdate(@Param("taskId") String taskId);
}
