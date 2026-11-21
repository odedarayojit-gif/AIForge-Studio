package com.aiforge.backend.repository;

import com.aiforge.backend.entity.AuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface AuditLogRepository
        extends JpaRepository<AuditLog, Long> {


    Page<AuditLog> findAllByOrderByCreatedAtDesc(
            Pageable pageable
    );


    Page<AuditLog> findByActionContainingIgnoreCaseOrAdminEmailContainingIgnoreCaseOrTargetContainingIgnoreCase(
            String action,
            String adminEmail,
            String target,
            Pageable pageable
    );

}