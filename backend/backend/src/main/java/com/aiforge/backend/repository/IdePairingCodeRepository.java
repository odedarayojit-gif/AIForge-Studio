package com.aiforge.backend.repository;

import com.aiforge.backend.entity.IdePairingCode;
import com.aiforge.backend.entity.User;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface IdePairingCodeRepository
        extends JpaRepository<IdePairingCode, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT p
            FROM IdePairingCode p
            WHERE p.codeHash = :codeHash
            """)
    Optional<IdePairingCode> findByCodeHashForUpdate(
            @Param("codeHash") String codeHash
    );

    void deleteByUser(User user);

}