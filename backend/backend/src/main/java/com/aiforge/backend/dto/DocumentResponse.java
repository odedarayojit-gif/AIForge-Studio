package com.aiforge.backend.dto;

public class DocumentResponse {

    private Long id;
    private String fileName;

    public DocumentResponse() {
    }

    public DocumentResponse(Long id, String fileName) {
        this.id = id;
        this.fileName = fileName;
    }

    public Long getId() {
        return id;
    }

    public String getFileName() {
        return fileName;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }
}