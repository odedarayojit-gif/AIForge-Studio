package com.aiforge.backend.discovery;

import com.aiforge.backend.entity.User;
import jakarta.persistence.*;
import java.time.Instant;

/**
 * User-specific provider connection state.
 * Never stores passwords, JWTs, cookies, browser storage secrets, or session tokens.
 */
@Entity
@Table(
        name = "user_provider_connections",
        indexes = {
                @Index(name = "idx_user_provider_connections_user_status", columnList = "user_id,connection_status")
        },
        uniqueConstraints = {
                @UniqueConstraint(name = "ux_user_provider_connections_user_provider", columnNames = {"user_id", "provider_id"})
        }
)
public class UserProviderConnection {

    @Id
    @Column(name = "connection_id", nullable = false, length = 36)
    private String connectionId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "provider_id", nullable = false, length = 100)
    private String providerId;

    @Column(name = "connection_status", nullable = false, length = 32)
    private String connectionStatus;

    @Column(name = "authorized_mechanism", length = 64)
    private String authorizedMechanism;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "authorized_at")
    private Instant authorizedAt;

    @Column(name = "last_checked_at")
    private Instant lastCheckedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public UserProviderConnection() {}

    public String getConnectionId() { return connectionId; }
    public void setConnectionId(String connectionId) { this.connectionId = connectionId; }
    public User getUser() { return user; }
    public void setUser(User user) { this.user = user; }
    public String getProviderId() { return providerId; }
    public void setProviderId(String providerId) { this.providerId = providerId; }
    public String getConnectionStatus() { return connectionStatus; }
    public void setConnectionStatus(String connectionStatus) { this.connectionStatus = connectionStatus; }
    public String getAuthorizedMechanism() { return authorizedMechanism; }
    public void setAuthorizedMechanism(String authorizedMechanism) { this.authorizedMechanism = authorizedMechanism; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public Instant getAuthorizedAt() { return authorizedAt; }
    public void setAuthorizedAt(Instant authorizedAt) { this.authorizedAt = authorizedAt; }
    public Instant getLastCheckedAt() { return lastCheckedAt; }
    public void setLastCheckedAt(Instant lastCheckedAt) { this.lastCheckedAt = lastCheckedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
