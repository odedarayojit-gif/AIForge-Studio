package com.aiforge.backend.dto;

import java.util.List;

public class ChatResponse {

    private Long conversationId;
    private String prompt;
    private String response;
    private List<SourceInfo> sources;

    public ChatResponse() {
    }

    // New constructor with conversationId
    public ChatResponse(
            Long conversationId,
            String prompt,
            String response,
            List<SourceInfo> sources
    ) {
        this.conversationId = conversationId;
        this.prompt = prompt;
        this.response = response;
        this.sources = sources;
    }

    // Old constructor bhi rakho
    // taaki existing code me errors na aaye
    public ChatResponse(
            String prompt,
            String response,
            List<SourceInfo> sources
    ) {
        this.prompt = prompt;
        this.response = response;
        this.sources = sources;
    }

    public Long getConversationId() {
        return conversationId;
    }

    public void setConversationId(Long conversationId) {
        this.conversationId = conversationId;
    }

    public String getPrompt() {
        return prompt;
    }

    public void setPrompt(String prompt) {
        this.prompt = prompt;
    }

    public String getResponse() {
        return response;
    }

    public void setResponse(String response) {
        this.response = response;
    }

    public List<SourceInfo> getSources() {
        return sources;
    }

    public void setSources(List<SourceInfo> sources) {
        this.sources = sources;
    }
}