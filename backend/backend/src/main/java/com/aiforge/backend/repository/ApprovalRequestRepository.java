package com.aiforge.backend.repository;

import com.aiforge.backend.entity.ApprovalRequest;
import com.aiforge.backend.entity.ApprovalState;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ApprovalRequestRepository extends JpaRepository<ApprovalRequest, String> {

    List<ApprovalRequest> findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(String taskId, Long userId);

    List<ApprovalRequest> findByTask_TaskIdAndStatusOrderByCreatedAtAsc(String taskId, ApprovalState status);

    Optional<ApprovalRequest> findByTask_TaskIdAndIdempotencyKey(String taskId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        select ar
        from ApprovalRequest ar
        where ar.approvalId = :approvalId
          and ar.task.taskId = :taskId
          and ar.user.id = :userId
        """)
    Optional<ApprovalRequest> findOwnedForUpdate(
            @Param("approvalId") String approvalId,
            @Param("taskId") String taskId,
            @Param("userId") Long userId
    );
}
