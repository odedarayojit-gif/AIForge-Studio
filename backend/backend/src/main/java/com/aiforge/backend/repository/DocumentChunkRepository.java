package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Document;
import com.aiforge.backend.entity.DocumentChunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface DocumentChunkRepository extends JpaRepository<DocumentChunk, Long> {

    void deleteByDocumentId(Long documentId);
    void deleteByDocument(Document document);

    List<DocumentChunk> findByDocumentIdOrderByChunkIndex(
            Long documentId
    );

    @Query(value = """
            SELECT dc.*
            FROM document_chunks dc
            JOIN documents d
            ON dc.document_id = d.id
            WHERE d.user_email = :email
            ORDER BY dc.embedding <=> CAST(:embedding AS vector)
            LIMIT :limit
            """, nativeQuery = true)
    List<DocumentChunk> findTopSimilarChunks(
            @Param("embedding") String embedding,
            @Param("email") String email,
            @Param("limit") int limit
    );

    @Query(value = """
            SELECT dc.*
            FROM document_chunks dc
            JOIN documents d
            ON dc.document_id = d.id
            WHERE d.user_email = :email
              AND d.id IN (:documentIds)
            ORDER BY dc.embedding <=> CAST(:embedding AS vector)
            LIMIT :limit
            """, nativeQuery = true)
    List<DocumentChunk> findTopSimilarChunksFromDocuments(
            @Param("embedding") String embedding,
            @Param("email") String email,
            @Param("documentIds") List<Long> documentIds,
            @Param("limit") int limit
    );

    @Query(value = """
        SELECT dc.*
        FROM document_chunks dc
        JOIN documents d
        ON dc.document_id = d.id
        WHERE d.user_email = :email
          AND d.id IN (:documentIds)
          AND dc.content ~* CONCAT(
                'practical\\s*[-–—:]?\\s*',
                :practicalNumber,
                '([^0-9]|$)'
          )
        ORDER BY dc.chunk_index
        LIMIT :limit
        """, nativeQuery = true)
    List<DocumentChunk> findPracticalChunksFromDocuments(
            @Param("practicalNumber") String practicalNumber,
            @Param("email") String email,
            @Param("documentIds") List<Long> documentIds,
            @Param("limit") int limit
    );

    @Query(value = """
    SELECT dc.*
    FROM document_chunks dc
    JOIN documents d
        ON dc.document_id = d.id
    WHERE d.user_email = :email
      AND dc.document_id = :documentId
      AND dc.chunk_index BETWEEN :startIndex AND :endIndex
    ORDER BY dc.chunk_index
    """, nativeQuery = true)
    List<DocumentChunk> findChunkRange(
            @Param("documentId") Long documentId,
            @Param("email") String email,
            @Param("startIndex") Integer startIndex,
            @Param("endIndex") Integer endIndex
    );


    @Query(value = """
    SELECT dc.*
    FROM document_chunks dc
    JOIN documents d
        ON dc.document_id = d.id
    WHERE d.user_email = :email
      AND d.id IN (:documentIds)
      AND dc.page_number = :pageNumber
    ORDER BY dc.chunk_index
    """, nativeQuery = true)
    List<DocumentChunk> findChunksByPageNumber(
            @Param("pageNumber") Integer pageNumber,
            @Param("email") String email,
            @Param("documentIds") List<Long> documentIds
    );


    @Query(value = """
    SELECT dc.*
    FROM document_chunks dc
    JOIN documents d
        ON dc.document_id = d.id
    WHERE d.user_email = :email
      AND d.id IN (:documentIds)
      AND LOWER(dc.content) LIKE
          LOWER(CONCAT('%', :keyword, '%'))
    ORDER BY dc.chunk_index
    LIMIT :limit
    """, nativeQuery = true)
    List<DocumentChunk> findKeywordChunksFromDocuments(
            @Param("keyword") String keyword,
            @Param("email") String email,
            @Param("documentIds") List<Long> documentIds,
            @Param("limit") int limit
    );

    @Query(value = """
        SELECT dc.*
        FROM document_chunks dc
        JOIN documents d
        ON dc.document_id = d.id
        WHERE d.user_email = :email
          AND d.id = :documentId
          AND LOWER(dc.content) LIKE
              LOWER(CONCAT('%', :phrase, '%'))
        ORDER BY dc.chunk_index
        LIMIT :limit
        """, nativeQuery = true)
    List<DocumentChunk> findChunksContainingPhrase(
            @Param("phrase") String phrase,
            @Param("email") String email,
            @Param("documentId") Long documentId,
            @Param("limit") int limit
    );

}