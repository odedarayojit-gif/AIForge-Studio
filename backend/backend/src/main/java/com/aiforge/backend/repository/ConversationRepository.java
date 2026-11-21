package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Conversation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface ConversationRepository
        extends JpaRepository<Conversation, Long> {

    void deleteByIdAndUserEmail(
            Long id,
            String userEmail
    );

    void deleteByUserEmail(String userEmail);

    Page<Conversation> findByUserEmailOrderByPinnedDescCreatedAtDesc(
            String userEmail,
            Pageable pageable
    );

    List<Conversation> findByUserEmailOrderByPinnedDescCreatedAtDesc(
            String userEmail
    );

    List<Conversation> findByUserEmailAndPinnedTrue(
            String userEmail
    );

    List<Conversation> findByFolderIdAndUserEmailOrderByCreatedAtDesc(
            Long folderId,
            String userEmail
    );

    Optional<Conversation> findByIdAndUserEmail(
            Long id,
            String userEmail
    );

    List<Conversation>
    findByUserEmailAndTitleContainingIgnoreCaseOrderByCreatedAtDesc(
            String userEmail,
            String keyword
    );
}