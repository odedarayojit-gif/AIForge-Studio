package com.aiforge.backend.entity;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(
        name = "approval_requests",
        indexes = {
                @Index(name = "idx_approval_requests_task_status", columnList = "task_id,status"),
                @Index(name = "idx_approval_requests_user_status", columnList = "user_id,status")
        },
        uniqueConstraints = {
                @UniqueConstraint(name = "ux_approval_requests_task_idempotency", columnNames = {"task_id", "idempotency_key"})
        }
)
public class ApprovalRequest {

    @Id
    @Column(name = "approval_id", nullable = false, length = 36, updatable = false)
    private String approvalId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "task_id", nullable = false)
    private AgentTask task;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "action_type", nullable = false, length = 100)
    private String actionType;

    @Column(name = "resource_or_destination", nullable = false, length = 500)
    private String resourceOrDestination;

    @Column(name = "action_preview", nullable = false, columnDefinition = "text")
    private String actionPreview;

    @Column(name = "payload_hash", nullable = false, length = 64)
    private String payloadHash;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "risk_level", nullable = false, length = 16)
    private ApprovalRiskLevel riskLevel;

    @Column(name = "policy_name", nullable = false, length = 64)
    private String policyName;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ApprovalState status;

    @Column(name = "nonce_hash", nullable = false, length = 64)
    private String nonceHash;

    @Column(name = "second_nonce_hash", length = 64)
    private String secondNonceHash;

    @Column(name = "confirmation_step", nullable = false)
    private int confirmationStep;

    @Column(name = "required_confirmations", nullable = false)
    private int requiredConfirmations;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "decided_by_user_id")
    private Long decidedByUserId;

    @Column(name = "decision_note", length = 500)
    private String decisionNote;

    @Column(name = "audit_history_json", nullable = false, columnDefinition = "text")
    private String auditHistoryJson;

    @Column(name = "execution_state", length = 32)
    private String executionState;

    @Column(name = "executing_worker_id", length = 100)
    private String executingWorkerId;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    public ApprovalRequest() {
    }

    public String getApprovalId() { return approvalId; }
    public void setApprovalId(String approvalId) { this.approvalId = approvalId; }

    public AgentTask getTask() { return task; }
    public void setTask(AgentTask task) { this.task = task; }

    public User getUser() { return user; }
    public void setUser(User user) { this.user = user; }

    public String getActionType() { return actionType; }
    public void setActionType(String actionType) { this.actionType = actionType; }

    public String getResourceOrDestination() { return resourceOrDestination; }
    public void setResourceOrDestination(String resourceOrDestination) { this.resourceOrDestination = resourceOrDestination; }

    public String getActionPreview() { return actionPreview; }
    public void setActionPreview(String actionPreview) { this.actionPreview = actionPreview; }

    public String getPayloadHash() { return payloadHash; }
    public void setPayloadHash(String payloadHash) { this.payloadHash = payloadHash; }

    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }

    public ApprovalRiskLevel getRiskLevel() { return riskLevel; }
    public void setRiskLevel(ApprovalRiskLevel riskLevel) { this.riskLevel = riskLevel; }

    public String getPolicyName() { return policyName; }
    public void setPolicyName(String policyName) { this.policyName = policyName; }

    public ApprovalState getStatus() { return status; }
    public void setStatus(ApprovalState status) { this.status = status; }

    public String getNonceHash() { return nonceHash; }
    public void setNonceHash(String nonceHash) { this.nonceHash = nonceHash; }

    public String getSecondNonceHash() { return secondNonceHash; }
    public void setSecondNonceHash(String secondNonceHash) { this.secondNonceHash = secondNonceHash; }

    public int getConfirmationStep() { return confirmationStep; }
    public void setConfirmationStep(int confirmationStep) { this.confirmationStep = confirmationStep; }

    public int getRequiredConfirmations() { return requiredConfirmations; }
    public void setRequiredConfirmations(int requiredConfirmations) { this.requiredConfirmations = requiredConfirmations; }

    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public Instant getDecidedAt() { return decidedAt; }
    public void setDecidedAt(Instant decidedAt) { this.decidedAt = decidedAt; }

    public Long getDecidedByUserId() { return decidedByUserId; }
    public void setDecidedByUserId(Long decidedByUserId) { this.decidedByUserId = decidedByUserId; }

    public String getDecisionNote() { return decisionNote; }
    public void setDecisionNote(String decisionNote) { this.decisionNote = decisionNote; }

    public String getAuditHistoryJson() { return auditHistoryJson; }
    public void setAuditHistoryJson(String auditHistoryJson) { this.auditHistoryJson = auditHistoryJson; }

    public String getExecutionState() { return executionState; }
    public void setExecutionState(String executionState) { this.executionState = executionState; }

    public String getExecutingWorkerId() { return executingWorkerId; }
    public void setExecutingWorkerId(String executingWorkerId) { this.executingWorkerId = executingWorkerId; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }
}
