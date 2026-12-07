package com.aiforge.backend.dto;

import java.time.LocalDateTime;

public class ProjectResponse {

    private final Long id;
    private final String name;
    private final String projectPath;
    private final LocalDateTime createdAt;


    public ProjectResponse(
            Long id,
            String name,
            LocalDateTime createdAt
    ) {
        this(id, name, null, createdAt);
    }

    public ProjectResponse(
            Long id,
            String name,
            String projectPath,
            LocalDateTime createdAt
    ) {

        this.id = id;
        this.name = name;
        this.projectPath = projectPath;
        this.createdAt = createdAt;
    }


    public Long getId() {
        return id;
    }


    public String getName() {
        return name;
    }

    public String getProjectPath() {
        return projectPath;
    }


    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}