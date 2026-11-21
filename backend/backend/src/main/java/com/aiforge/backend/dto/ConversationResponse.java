package com.aiforge.backend.dto;

import java.time.LocalDateTime;

public class ConversationResponse {

    private Long id;
    private String title;
    private LocalDateTime createdAt;
    private Boolean pinned;
    private Long selectedProjectId;

    public ConversationResponse(
            Long id,
            String title,
            LocalDateTime createdAt,
            Boolean pinned,
            Long selectedProjectId
    ) {
        this.id = id;
        this.title = title;
        this.createdAt = createdAt;
        this.pinned = pinned;
        this.selectedProjectId = selectedProjectId;
    }

    public Long getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public Long getSelectedProjectId() {
        return selectedProjectId;
    }

    public Boolean getPinned() {
        return pinned;
    }

    public void setPinned(Boolean pinned) {
        this.pinned = pinned;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}