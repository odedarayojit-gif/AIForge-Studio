package com.aiforge.backend.service;

public class PageChunk {

    private final Integer pageNumber;
    private final String text;

    public PageChunk(Integer pageNumber, String text) {
        this.pageNumber = pageNumber;
        this.text = text;
    }

    public Integer getPageNumber() {
        return pageNumber;
    }

    public String getText() {
        return text;
    }
}