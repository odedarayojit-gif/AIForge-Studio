
package com.aiforge.backend.repository;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AgentTaskActionRepository
        extends JpaRepository<AgentTaskAction, Long> {

    List<AgentTaskAction>
    findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
            String taskId,
            Long userId
    );

    Optional<AgentTaskAction> findByTask_TaskIdAndIdempotencyKey(
            String taskId,
            String idempotencyKey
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
}
