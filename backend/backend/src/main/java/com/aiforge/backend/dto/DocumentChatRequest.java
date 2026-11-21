package com.aiforge.backend.dto;

import jakarta.validation.constraints.NotBlank;

public class DocumentChatRequest {

    @NotBlank
    private String question;

    public DocumentChatRequest() {
    }

    public DocumentChatRequest(String question) {
        this.question = question;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }
}