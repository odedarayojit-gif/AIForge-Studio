package com.aiforge.backend.entity;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "engineering_task_policies")
public class EngineeringTaskPolicy {

    @Id
    @Column(name = "policy_id", length = 36, nullable = false, updatable = false)
    private String policyId;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "task_id", nullable = false, unique = true, updatable = false)
    private AgentTask task;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "project_id", nullable = false, updatable = false)
    private Project project;

    @Column(name = "created_by_user_id", nullable = false, updatable = false)
    private Long createdByUserId;

    @Column(name = "authorized_by_user_id", nullable = false, updatable = false)
    private Long authorizedByUserId;

    @Column(name = "policy_version", nullable = false)
    private int policyVersion = 1;

    @Column(name = "policy_hash", length = 64, nullable = false)
    private String policyHash;

    @Column(name = "allowed_paths_json", columnDefinition = "TEXT", nullable = false)
    private String allowedPathsJson;

    @Column(name = "protected_paths_json", columnDefinition = "TEXT", nullable = false)
    private String protectedPathsJson;

    @Column(name = "target_files_json", columnDefinition = "TEXT", nullable = false)
    private String targetFilesJson;

    @Column(name = "validation_profile", length = 64, nullable = false)
    private String validationProfile;

    @Column(name = "validation_command", length = 500, nullable = false)
    private String validationCommand;

    @Column(name = "max_fix_iterations", nullable = false)
    private int maxFixIterations;

    @Column(name = "requires_approval", nullable = false)
    private boolean requiresApproval;

    @Column(name = "allow_network", nullable = false)
    private boolean allowNetwork;

    @Column(name = "allow_package_install", nullable = false)
    private boolean allowPackageInstall;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "authorized_at", nullable = false)
    private Instant authorizedAt;

    @Column(name = "audit_history_json", columnDefinition = "TEXT", nullable = false)
    private String auditHistoryJson;

    public String getPolicyId() { return policyId; }
    public void setPolicyId(String policyId) { this.policyId = policyId; }

    public AgentTask getTask() { return task; }
    public void setTask(AgentTask task) { this.task = task; }

    public Project getProject() { return project; }
    public void setProject(Project project) { this.project = project; }

    public Long getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(Long createdByUserId) { this.createdByUserId = createdByUserId; }

    public Long getAuthorizedByUserId() { return authorizedByUserId; }
    public void setAuthorizedByUserId(Long authorizedByUserId) { this.authorizedByUserId = authorizedByUserId; }

    public int getPolicyVersion() { return policyVersion; }
    public void setPolicyVersion(int policyVersion) { this.policyVersion = policyVersion; }

    public String getPolicyHash() { return policyHash; }
    public void setPolicyHash(String policyHash) { this.policyHash = policyHash; }

    public String getAllowedPathsJson() { return allowedPathsJson; }
    public void setAllowedPathsJson(String allowedPathsJson) { this.allowedPathsJson = allowedPathsJson; }

    public String getProtectedPathsJson() { return protectedPathsJson; }
    public void setProtectedPathsJson(String protectedPathsJson) { this.protectedPathsJson = protectedPathsJson; }

    public String getTargetFilesJson() { return targetFilesJson; }
    public void setTargetFilesJson(String targetFilesJson) { this.targetFilesJson = targetFilesJson; }

    public String getValidationProfile() { return validationProfile; }
    public void setValidationProfile(String validationProfile) { this.validationProfile = validationProfile; }

    public String getValidationCommand() { return validationCommand; }
    public void setValidationCommand(String validationCommand) { this.validationCommand = validationCommand; }

    public int getMaxFixIterations() { return maxFixIterations; }
    public void setMaxFixIterations(int maxFixIterations) { this.maxFixIterations = maxFixIterations; }

    public boolean isRequiresApproval() { return requiresApproval; }
    public void setRequiresApproval(boolean requiresApproval) { this.requiresApproval = requiresApproval; }

    public boolean isAllowNetwork() { return allowNetwork; }
    public void setAllowNetwork(boolean allowNetwork) { this.allowNetwork = allowNetwork; }

    public boolean isAllowPackageInstall() { return allowPackageInstall; }
    public void setAllowPackageInstall(boolean allowPackageInstall) { this.allowPackageInstall = allowPackageInstall; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getAuthorizedAt() { return authorizedAt; }
    public void setAuthorizedAt(Instant authorizedAt) { this.authorizedAt = authorizedAt; }

    public String getAuditHistoryJson() { return auditHistoryJson; }
    public void setAuditHistoryJson(String auditHistoryJson) { this.auditHistoryJson = auditHistoryJson; }
}
