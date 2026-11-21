package com.aiforge.backend.dto;

public class SourceInfo {

    private Long documentId;
    private String fileName;
    private Integer pageNumber;

    public SourceInfo() {
    }

    public SourceInfo(
            Long documentId,
            String fileName,
            Integer pageNumber
    ) {
        this.documentId = documentId;
        this.fileName = fileName;
        this.pageNumber = pageNumber;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public String getFileName() {
        return fileName;
    }

    public Integer getPageNumber() {
        return pageNumber;
    }

    public void setDocumentId(Long documentId) {
        this.documentId = documentId;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public void setPageNumber(Integer pageNumber) {
        this.pageNumber = pageNumber;
    }
}