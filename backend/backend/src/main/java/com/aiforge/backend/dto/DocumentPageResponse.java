package com.aiforge.backend.dto;

public class DocumentPageResponse {

    private Long documentId;
    private String fileName;
    private Integer pageNumber;
    private String content;

    public DocumentPageResponse() {
    }

    public DocumentPageResponse(
            Long documentId,
            String fileName,
            Integer pageNumber,
            String content
    ) {
        this.documentId = documentId;
        this.fileName = fileName;
        this.pageNumber = pageNumber;
        this.content = content;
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

    public String getContent() {
        return content;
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

    public void setContent(String content) {
        this.content = content;
    }
}