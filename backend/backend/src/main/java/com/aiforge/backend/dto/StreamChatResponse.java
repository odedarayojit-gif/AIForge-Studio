package com.aiforge.backend.dto;

public class StreamChatResponse {

    private String text;


    public StreamChatResponse(String text) {
        this.text = text;
    }


    public String getText() {
        return text;
    }
}