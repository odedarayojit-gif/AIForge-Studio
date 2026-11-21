package com.aiforge.backend.repository;

import com.aiforge.backend.entity.IdeConnector;
import com.aiforge.backend.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.time.Instant;
import org.springframework.data.jpa.repository.EntityGraph;

public interface IdeConnectorRepository
        extends JpaRepository<IdeConnector, Long> {


    @EntityGraph(attributePaths = "user")
    Optional<IdeConnector> findByTokenHashAndRevokedAtIsNullAndExpiresAtAfter(
            String tokenHash,
            Instant now
    );

    List<IdeConnector> findByUser_IdOrderByCreatedAtDesc(
            Long userId
    );

    Optional<IdeConnector> findByIdAndUser_Id(
            Long id,
            Long userId
    );

    List<IdeConnector> findByUser_EmailOrderByCreatedAtDesc(
            String email
    );

    Optional<IdeConnector> findByIdAndUser_Email(
            Long id,
            String email
    );


    void deleteByUser(User user);
}