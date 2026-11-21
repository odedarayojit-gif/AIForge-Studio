package com.aiforge.backend.dto;

public class AdminStatsResponse {

    private long totalUsers;
    private long totalConversations;
    private long totalMessages;
    private long totalDocuments;

    public AdminStatsResponse(
            long totalUsers,
            long totalConversations,
            long totalMessages,
            long totalDocuments
    ) {
        this.totalUsers = totalUsers;
        this.totalConversations = totalConversations;
        this.totalMessages = totalMessages;
        this.totalDocuments = totalDocuments;
    }

    public long getTotalUsers() {
        return totalUsers;
    }

    public long getTotalConversations() {
        return totalConversations;
    }

    public long getTotalMessages() {
        return totalMessages;
    }

    public long getTotalDocuments() {
        return totalDocuments;
    }
}