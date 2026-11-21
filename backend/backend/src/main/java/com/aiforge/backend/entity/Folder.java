package com.aiforge.backend.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "folders")
public class Folder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String name;

    private String userEmail;

    private LocalDateTime createdAt;

    @Column(nullable = false)
    private Boolean pinned = false;

    public Folder() {
    }

    public Folder(Long id,
                  String name,
                  String userEmail,
                  LocalDateTime createdAt,
                  Boolean pinned) {

        this.id = id;
        this.name = name;
        this.userEmail = userEmail;
        this.createdAt = createdAt;
        this.pinned = pinned;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getUserEmail() {
        return userEmail;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public Boolean getPinned() {
        return pinned;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setUserEmail(String userEmail) {
        this.userEmail = userEmail;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public void setPinned(Boolean pinned) {
        this.pinned = pinned;
    }
}