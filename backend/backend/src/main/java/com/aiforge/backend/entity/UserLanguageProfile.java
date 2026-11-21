package com.aiforge.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;

@Entity
@Table(
        name = "user_language_profiles",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_user_language_profile_email",
                        columnNames = "user_email"
                )
        }
)
public class UserLanguageProfile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(
            name = "user_email",
            nullable = false,
            unique = true
    )
    private String userEmail;

    @Column(
            name = "preferred_language",
            nullable = false
    )
    private String preferredLanguage;

    @Column(
            name = "preferred_script",
            nullable = false
    )
    private String preferredScript;

    @Column(
            name = "preferred_style",
            nullable = false
    )
    private String preferredStyle;

    @Column(
            name = "language_statistics",
            columnDefinition = "TEXT"
    )
    private String languageStatistics;

    @Column(
            name = "total_messages",
            nullable = false
    )
    private long totalMessages;

    @Column(
            name = "last_detected_language"
    )
    private String lastDetectedLanguage;

    @Column(
            name = "last_detected_script"
    )
    private String lastDetectedScript;

    @Column(
            name = "last_detected_style"
    )
    private String lastDetectedStyle;

    @Column(
            name = "updated_at",
            nullable = false
    )
    private LocalDateTime updatedAt;

    public UserLanguageProfile() {
    }

    public UserLanguageProfile(
            String userEmail
    ) {
        this.userEmail = userEmail;
        this.preferredLanguage = "unknown";
        this.preferredScript = "unknown";
        this.preferredStyle = "natural";
        this.languageStatistics = "{}";
        this.totalMessages = 0L;
        this.updatedAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public String getUserEmail() {
        return userEmail;
    }

    public void setUserEmail(
            String userEmail
    ) {
        this.userEmail = userEmail;
    }

    public String getPreferredLanguage() {
        return preferredLanguage;
    }

    public void setPreferredLanguage(
            String preferredLanguage
    ) {
        this.preferredLanguage = preferredLanguage;
    }

    public String getPreferredScript() {
        return preferredScript;
    }

    public void setPreferredScript(
            String preferredScript
    ) {
        this.preferredScript = preferredScript;
    }

    public String getPreferredStyle() {
        return preferredStyle;
    }

    public void setPreferredStyle(
            String preferredStyle
    ) {
        this.preferredStyle = preferredStyle;
    }

    public String getLanguageStatistics() {
        return languageStatistics;
    }

    public void setLanguageStatistics(
            String languageStatistics
    ) {
        this.languageStatistics = languageStatistics;
    }

    public long getTotalMessages() {
        return totalMessages;
    }

    public void setTotalMessages(
            long totalMessages
    ) {
        this.totalMessages = totalMessages;
    }

    public String getLastDetectedLanguage() {
        return lastDetectedLanguage;
    }

    public void setLastDetectedLanguage(
            String lastDetectedLanguage
    ) {
        this.lastDetectedLanguage = lastDetectedLanguage;
    }

    public String getLastDetectedScript() {
        return lastDetectedScript;
    }

    public void setLastDetectedScript(
            String lastDetectedScript
    ) {
        this.lastDetectedScript = lastDetectedScript;
    }

    public String getLastDetectedStyle() {
        return lastDetectedStyle;
    }

    public void setLastDetectedStyle(
            String lastDetectedStyle
    ) {
        this.lastDetectedStyle = lastDetectedStyle;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(
            LocalDateTime updatedAt
    ) {
        this.updatedAt = updatedAt;
    }
}