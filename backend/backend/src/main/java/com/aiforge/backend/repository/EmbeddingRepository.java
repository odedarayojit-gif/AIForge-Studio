package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Embedding;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;

public interface EmbeddingRepository
        extends JpaRepository<Embedding, Long> {

    void deleteByConversationId(Long conversationId);
    void deleteByUserEmail(String userEmail);
    List<Embedding> findByEmbedding1536IsNull();


    // =====================================================
// CHECK ACTIVE SEARCHABLE MEMORIES
// =====================================================

    @Query(value = """
    SELECT EXISTS (
        SELECT 1
        FROM embeddings e
        JOIN messages m
            ON m.id = e.message_id
        WHERE e.user_email = :email
          AND m.role = 'USER'
          AND e.embedding_1536 IS NOT NULL
          AND e.is_active = true
    )
    """,
            nativeQuery = true)
    boolean existsSearchableUserMemory1536(
            @Param("email") String email
    );

    @Query(value = """
        SELECT
            e.id,
            e.conversation_id,
            e.message_id,
            e.user_email,
            e.content,
            e.embedding,
            e.embedding_1536,
            e.memory_type,
            e.memory_key,
            e.is_active,
            e.created_at
        FROM embeddings e
        JOIN messages m
            ON m.id = e.message_id
        WHERE e.user_email = :email
          AND m.role = 'USER'
          AND e.embedding_1536 IS NOT NULL
          AND e.is_active = true
          AND (e.embedding_1536 <=> CAST(:vector AS vector)) < :threshold
        ORDER BY e.embedding_1536 <=> CAST(:vector AS vector)
        LIMIT :limit
        """,
            nativeQuery = true)
    List<Embedding> findRelevantUserMemories1536(
            @Param("vector") String vector,
            @Param("email") String email,
            @Param("threshold") double threshold,
            @Param("limit") int limit
    );
    @Modifying
    @Transactional
    @Query(value = """
        UPDATE embeddings
        SET is_active = false
        WHERE user_email = :email
          AND memory_key = :memoryKey
          AND is_active = true
        """,
            nativeQuery = true)
    int deactivateActiveMemoriesByKey(
            @Param("email") String email,
            @Param("memoryKey") String memoryKey
    );
}