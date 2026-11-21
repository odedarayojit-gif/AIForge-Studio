package com.aiforge.backend.repository;

import com.aiforge.backend.entity.RefreshToken;
import com.aiforge.backend.entity.User;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RefreshTokenRepository
        extends JpaRepository<RefreshToken, Long> {

    Optional<RefreshToken> findByToken(
            String token
    );

    Optional<RefreshToken> findByUser(
            User user
    );

    void deleteByUser(
            User user
    );


    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT r
            FROM RefreshToken r
            WHERE r.token = :token
            """)
    Optional<RefreshToken> findByTokenForUpdate(
            @Param("token") String token
    );
}