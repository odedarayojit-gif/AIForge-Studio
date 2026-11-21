package com.aiforge.backend.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "embeddings")
public class Embedding {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long conversationId;

    private Long messageId;

    private String userEmail;

    @Column(columnDefinition = "TEXT")
    private String content;

    @Column(name = "embedding_1536")
    @JdbcTypeCode(SqlTypes.VECTOR)
    private float[] embedding1536;

    @Column(name = "memory_type")
    private String memoryType;

    @JdbcTypeCode(SqlTypes.VECTOR)
    @Column(columnDefinition = "vector(3072)")
    private float[] embedding;

    @Column(name = "memory_key")
    private String memoryKey;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    private LocalDateTime createdAt = LocalDateTime.now();


    public Embedding() {
    }


    public Long getId() {
        return id;
    }

    public Long getConversationId() {
        return conversationId;
    }

    public Long getMessageId() {
        return messageId;
    }

    public String getUserEmail() {
        return userEmail;
    }

    public String getContent() {
        return content;
    }

    public float[] getEmbedding() {
        return embedding;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }


    public void setConversationId(Long conversationId) {
        this.conversationId = conversationId;
    }

    public void setMessageId(Long messageId) {
        this.messageId = messageId;
    }

    public void setUserEmail(String userEmail) {
        this.userEmail = userEmail;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public void setEmbedding(float[] embedding) {
        this.embedding = embedding;
    }

    public float[] getEmbedding1536() {
        return embedding1536;
    }

    public String getMemoryKey() {
        return memoryKey;
    }

    public void setMemoryKey(String memoryKey) {
        this.memoryKey = memoryKey;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public void setEmbedding1536(float[] embedding1536) {
        this.embedding1536 = embedding1536;
    }

    public String getMemoryType() {
        return memoryType;
    }

    public void setMemoryType(String memoryType) {
        this.memoryType = memoryType;
    }
}
