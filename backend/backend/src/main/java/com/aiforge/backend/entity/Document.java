package com.aiforge.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "documents")
public class Document {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String fileName;

    @Column(columnDefinition = "TEXT")
    private String content;

    private String userEmail;

    private LocalDateTime uploadedAt;

    private String filePath;

    private String fileType;

    private Long fileSize;



    public Document() {
    }

    public Document(Long id,
                    String fileName,
                    String content,
                    String userEmail,
                    LocalDateTime uploadedAt,
                    String filePath,
                    String fileType,
                    Long fileSize) {

        this.id = id;
        this.fileName = fileName;
        this.content = content;
        this.userEmail = userEmail;
        this.uploadedAt = uploadedAt;
        this.filePath = filePath;
        this.fileType = fileType;
        this.fileSize = fileSize;
    }

    public Long getId() {
        return id;
    }

    public String getFileName() {
        return fileName;
    }

    public String getContent() {
        return content;
    }

    public String getUserEmail() {
        return userEmail;
    }

    public LocalDateTime getUploadedAt() {
        return uploadedAt;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public void setUserEmail(String userEmail) {
        this.userEmail = userEmail;
    }

    public void setUploadedAt(LocalDateTime uploadedAt) {
        this.uploadedAt = uploadedAt;
    }

    public String getFilePath() {
        return filePath;
    }


    public String getFileType() {
        return fileType;
    }


    public Long getFileSize() {
        return fileSize;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }


    public void setFileType(String fileType) {
        this.fileType = fileType;
    }


    public void setFileSize(Long fileSize) {
        this.fileSize = fileSize;
    }
}