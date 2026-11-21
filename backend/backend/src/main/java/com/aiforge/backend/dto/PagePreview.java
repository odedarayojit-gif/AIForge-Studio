package com.aiforge.backend.dto;


public class PagePreview {


    private Integer pageNumber;

    private String content;


    public PagePreview() {
    }


    public PagePreview(
            Integer pageNumber,
            String content
    ) {
        this.pageNumber = pageNumber;
        this.content = content;
    }


    public Integer getPageNumber() {
        return pageNumber;
    }


    public String getContent() {
        return content;
    }


    public void setPageNumber(Integer pageNumber) {
        this.pageNumber = pageNumber;
    }


    public void setContent(String content) {
        this.content = content;
    }
}