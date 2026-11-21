package com.aiforge.backend.dto;

import java.util.List;

public class DocumentPreviewResponse {


    private String fileName;

    private Integer totalPages;

    private List<PagePreview> pages;


    public DocumentPreviewResponse() {
    }


    public DocumentPreviewResponse(
            String fileName,
            Integer totalPages,
            List<PagePreview> pages
    ) {
        this.fileName = fileName;
        this.totalPages = totalPages;
        this.pages = pages;
    }


    public String getFileName() {
        return fileName;
    }


    public Integer getTotalPages() {
        return totalPages;
    }


    public List<PagePreview> getPages() {
        return pages;
    }


    public void setFileName(String fileName) {
        this.fileName = fileName;
    }


    public void setTotalPages(Integer totalPages) {
        this.totalPages = totalPages;
    }


    public void setPages(List<PagePreview> pages) {
        this.pages = pages;
    }
}