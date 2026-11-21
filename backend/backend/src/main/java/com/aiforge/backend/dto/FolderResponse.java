package com.aiforge.backend.dto;

import java.time.LocalDateTime;

public class FolderResponse {

    private Long id;

    private String name;

    private LocalDateTime createdAt;

    private Boolean pinned;


    public FolderResponse(
            Long id,
            String name,
            LocalDateTime createdAt,
            Boolean pinned
    ) {
        this.id = id;
        this.name = name;
        this.createdAt = createdAt;
        this.pinned = pinned;
    }


    public Long getId() {
        return id;
    }


    public String getName() {
        return name;
    }


    public LocalDateTime getCreatedAt() {
        return createdAt;
    }


    public Boolean getPinned() {
        return pinned;
    }


    public void setId(Long id) {
        this.id = id;
    }


    public void setName(String name) {
        this.name = name;
    }


    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }


    public void setPinned(Boolean pinned) {
        this.pinned = pinned;
    }
}