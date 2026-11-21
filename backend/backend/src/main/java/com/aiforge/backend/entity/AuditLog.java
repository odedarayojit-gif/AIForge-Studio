package com.aiforge.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "audit_logs")
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;


    private String adminEmail;


    private String action;


    private String target;


    private LocalDateTime createdAt;


    public AuditLog() {
    }


    public AuditLog(
            Long id,
            String adminEmail,
            String action,
            String target,
            LocalDateTime createdAt
    ) {
        this.id = id;
        this.adminEmail = adminEmail;
        this.action = action;
        this.target = target;
        this.createdAt = createdAt;
    }


    public Long getId() {
        return id;
    }


    public String getAdminEmail() {
        return adminEmail;
    }


    public String getAction() {
        return action;
    }


    public String getTarget() {
        return target;
    }


    public LocalDateTime getCreatedAt() {
        return createdAt;
    }


    public void setId(Long id) {
        this.id = id;
    }


    public void setAdminEmail(String adminEmail) {
        this.adminEmail = adminEmail;
    }


    public void setAction(String action) {
        this.action = action;
    }


    public void setTarget(String target) {
        this.target = target;
    }


    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
