package com.aiforge.backend.entity;

import jakarta.persistence.*;
import jakarta.persistence.Column;
import java.time.LocalDateTime;
import java.util.List;

@Entity
@Table(name = "conversations")
public class Conversation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne
    @JoinColumn(name = "folder_id")
    private Folder folder;

    private String title;

    private String userEmail;

    private LocalDateTime createdAt;

    @Column(nullable = false)
    private Boolean pinned = false;

    @OneToMany(
            mappedBy = "conversation",
            cascade = CascadeType.ALL,
            orphanRemoval = true
    )
    private List<Message> messages;

    @Column(name = "last_document_id")
    private Long lastDocumentId;

    @Column(name = "last_topic")
    private String lastTopic;

    @Column(name = "selected_document_ids", length = 1000)
    private String selectedDocumentIds;

    @Column(name = "selected_project_id")
    private Long selectedProjectId;

    public Conversation() {
    }

    public Conversation(Long id,
                        String title,
                        String userEmail,
                        LocalDateTime createdAt) {
        this.id = id;
        this.title = title;
        this.userEmail = userEmail;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public Folder getFolder() {
        return folder;
    }


    public void setFolder(Folder folder) {
        this.folder = folder;
    }

    public String getTitle() {
        return title;
    }

    public String getUserEmail() {
        return userEmail;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public List<Message> getMessages() {
        return messages;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public void setUserEmail(String userEmail) {
        this.userEmail = userEmail;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public void setMessages(List<Message> messages) {
        this.messages = messages;
    }

    public Boolean getPinned() {
        return pinned;
    }

    public void setPinned(Boolean pinned) {
        this.pinned = pinned;
    }

    public Long getLastDocumentId() {
        return lastDocumentId;
    }

    public void setLastDocumentId(Long lastDocumentId) {
        this.lastDocumentId = lastDocumentId;
    }

    public String getLastTopic() {
        return lastTopic;
    }

    public void setLastTopic(String lastTopic) {
        this.lastTopic = lastTopic;
    }

    public String getSelectedDocumentIds() {
        return selectedDocumentIds;
    }

    public void setSelectedDocumentIds(String selectedDocumentIds) {
        this.selectedDocumentIds = selectedDocumentIds;
    }

    public Long getSelectedProjectId() {
        return selectedProjectId;
    }

    public void setSelectedProjectId(Long selectedProjectId) {
        this.selectedProjectId = selectedProjectId;
    }

}