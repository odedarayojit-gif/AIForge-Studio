package com.aiforge.backend.dto;

public class LoginResponse {

    private String message;
    private String accessToken;
    private String refreshToken;

    public LoginResponse() {
    }

    public LoginResponse(String message,
                         String accessToken,
                         String refreshToken) {

        this.message = message;
        this.accessToken = accessToken;
        this.refreshToken = refreshToken;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

    public String getRefreshToken() {
        return refreshToken;
    }

    public void setRefreshToken(String refreshToken) {
        this.refreshToken = refreshToken;
    }
}