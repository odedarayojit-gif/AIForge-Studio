package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Message;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MessageRepository extends JpaRepository<Message, Long> {

    void deleteByConversationId(Long conversationId);
    List<Message> findByConversationIdOrderByCreatedAtAsc(Long conversationId);

    List<Message> findTop20ByConversationIdOrderByCreatedAtDesc(
            Long conversationId
    );
}