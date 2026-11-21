package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Document;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DocumentRepository
        extends JpaRepository<Document, Long> {
    void deleteByUserEmail(String userEmail);

    List<Document> findByUserEmailOrderByUploadedAtDesc(
            String userEmail
    );

    Optional<Document> findByIdAndUserEmail(
            Long id,
            String userEmail
    );

    void deleteByIdAndUserEmail(
            Long id,
            String userEmail
    );

    List<Document> findByIdInAndUserEmail(
            List<Long> ids,
            String userEmail
    );

}