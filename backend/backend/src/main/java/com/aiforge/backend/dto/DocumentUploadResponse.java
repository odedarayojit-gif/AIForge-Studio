package com.aiforge.backend.dto;

import java.time.LocalDateTime;

public class DocumentUploadResponse {

    private Long id;
    private String fileName;
    private String fileType;
    private Long fileSize;
    private LocalDateTime uploadedAt;


    public DocumentUploadResponse(
            Long id,
            String fileName,
            String fileType,
            Long fileSize,
            LocalDateTime uploadedAt
    ) {

        this.id = id;
        this.fileName = fileName;
        this.fileType = fileType;
        this.fileSize = fileSize;
        this.uploadedAt = uploadedAt;
    }


    public Long getId() {
        return id;
    }


    public String getFileName() {
        return fileName;
    }


    public String getFileType() {
        return fileType;
    }


    public Long getFileSize() {
        return fileSize;
    }


    public LocalDateTime getUploadedAt() {
        return uploadedAt;
    }
}