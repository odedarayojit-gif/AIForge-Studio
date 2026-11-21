package com.aiforge.backend.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "document_chunks")
public class DocumentChunk {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne
    @JoinColumn(name = "document_id")
    private Document document;

    private Integer pageNumber;
    @Column(columnDefinition = "TEXT")
    private String content;

    @JdbcTypeCode(SqlTypes.VECTOR)
    @Column(columnDefinition = "vector(3072)")
    private float[] embedding;

    private Integer chunkIndex;

    public DocumentChunk() {
    }

    public DocumentChunk(Long id,
                         Document document,
                         String content,
                         float[] embedding,
                         Integer chunkIndex,
                         Integer pageNumber) {
        this.id = id;
        this.document = document;
        this.content = content;
        this.embedding = embedding;
        this.chunkIndex = chunkIndex;
        this.pageNumber = pageNumber;
    }

    public Long getId() {
        return id;
    }

    public Document getDocument() {
        return document;
    }

    public String getContent() {
        return content;
    }

    public Integer getPageNumber() {
        return pageNumber;
    }


    public void setPageNumber(Integer pageNumber) {
        this.pageNumber = pageNumber;
    }

    public float[] getEmbedding() {
        return embedding;
    }

    public Integer getChunkIndex() {
        return chunkIndex;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public void setDocument(Document document) {
        this.document = document;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public void setEmbedding(float[] embedding) {
        this.embedding = embedding;
    }

    public void setChunkIndex(Integer chunkIndex) {
        this.chunkIndex = chunkIndex;
    }
}