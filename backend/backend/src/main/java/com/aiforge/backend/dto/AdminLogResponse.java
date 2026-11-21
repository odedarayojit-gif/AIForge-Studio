package com.aiforge.backend.dto;

import java.time.LocalDateTime;

public class AdminLogResponse {

    private Long id;
    private String action;
    private String adminEmail;
    private String target;
    private LocalDateTime createdAt;


    public AdminLogResponse(
            Long id,
            String action,
            String adminEmail,
            String target,
            LocalDateTime createdAt
    ) {
        this.id = id;
        this.action = action;
        this.adminEmail = adminEmail;
        this.target = target;
        this.createdAt = createdAt;
    }


    public Long getId() {
        return id;
    }

    public String getAction() {
        return action;
    }

    public String getAdminEmail() {
        return adminEmail;
    }

    public String getTarget() {
        return target;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}