package com.aiforge.backend.dto;

import java.util.List;

public class ChatRequest {

    private String prompt;

    private String originalPrompt;

    private Boolean useMemory;

    private List<Long> documentIds;

    private String imageContext;

    private Long projectId;

    private String taskType;


    public String getPrompt() {
        return prompt;
    }

    public String getOriginalPrompt() {
        return originalPrompt;
    }

    public void setOriginalPrompt(String originalPrompt) {
        this.originalPrompt = originalPrompt;
    }

    public void setPrompt(String prompt) {
        this.prompt = prompt;
    }


    public Boolean getUseMemory() {
        return useMemory;
    }

    public void setUseMemory(Boolean useMemory) {
        this.useMemory = useMemory;
    }


    public List<Long> getDocumentIds() {
        return documentIds;
    }

    public void setDocumentIds(
            List<Long> documentIds
    ) {
        this.documentIds = documentIds;
    }


    public String getImageContext() {
        return imageContext;
    }

    public void setImageContext(
            String imageContext
    ) {
        this.imageContext = imageContext;
    }

    public String getTaskType() {
        return taskType;
    }

    public void setTaskType(String taskType) {
        this.taskType = taskType;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

}



