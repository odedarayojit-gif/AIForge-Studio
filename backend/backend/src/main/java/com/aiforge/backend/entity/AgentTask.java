
package com.aiforge.backend.entity;

import jakarta.persistence.*;
import java.time.Instant;


@Entity
@Table(
        name = "agent_tasks",
        indexes = {
                @Index(
                        name = "idx_agent_tasks_user_status",
                        columnList = "user_id,status"
                ),

                @Index(
                        name = "idx_agent_tasks_status_lease",
                        columnList = "status,lease_expires_at"
                ),

                @Index(
                        name = "idx_agent_tasks_user_created",
                        columnList = "user_id,created_at"
                ),

                @Index(
                        name = "idx_agent_tasks_project_id",
                        columnList = "project_id"
                ),

                @Index(
                        name = "idx_agent_tasks_user_project",
                        columnList = "user_id,project_id"
                )
        }
)
public class AgentTask {

    @Id
    @Column(
            name = "task_id",
            nullable = false,
            length = 32,
            updatable = false
    )
    private String taskId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "project_id",
            foreignKey = @ForeignKey(name = "fk_agent_tasks_project")
    )
    private Project project;

    @Column(nullable = false, length = 5000)
    private String goal;

    @Column(nullable = false, length = 32)
    private String status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "current_step", nullable = false)
    private int currentStep;

    @Column(name = "current_step_description", length = 500)
    private String currentStepDescription;

    @Column(
            name = "execution_plan_json",
            columnDefinition = "text"
    )
    private String executionPlanJson;

    @Column(
            name = "checkpoint_json",
            columnDefinition = "text"
    )
    private String checkpointJson;

    @Column(name = "worker_id", length = 100)
    private String workerId;

    @Column(name = "heartbeat_at")
    private Instant heartbeatAt;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "task_type", length = 64)
    private String taskType;

    @Column(name = "parent_task_id", length = 32)
    private String parentTaskId;

    @Column(name = "depends_on_json", columnDefinition = "text")
    private String dependsOnJson;

    @Column(name = "execution_stage_json", columnDefinition = "text")
    private String executionStageJson;

    public AgentTask() {
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public Project getProject() {
        return project;
    }

    public void setProject(Project project) {
        this.project = project;
    }

    public String getGoal() {
        return goal;
    }

    public void setGoal(String goal) {
        this.goal = goal;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public int getCurrentStep() {
        return currentStep;
    }

    public void setCurrentStep(int currentStep) {
        this.currentStep = currentStep;
    }

    public String getCurrentStepDescription() {
        return currentStepDescription;
    }

    public void setCurrentStepDescription(String currentStepDescription) {
        this.currentStepDescription = currentStepDescription;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public Instant getHeartbeatAt() {
        return heartbeatAt;
    }

    public void setHeartbeatAt(Instant heartbeatAt) {
        this.heartbeatAt = heartbeatAt;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public String getExecutionPlanJson() {
        return executionPlanJson;
    }

    public void setExecutionPlanJson(String executionPlanJson) {
        this.executionPlanJson = executionPlanJson;
    }

    public String getCheckpointJson() {
        return checkpointJson;
    }

    public void setCheckpointJson(String checkpointJson) {
        this.checkpointJson = checkpointJson;
    }

    public String getTaskType() {
        return taskType;
    }

    public void setTaskType(String taskType) {
        this.taskType = taskType;
    }

    public String getParentTaskId() {
        return parentTaskId;
    }

    public void setParentTaskId(String parentTaskId) {
        this.parentTaskId = parentTaskId;
    }

    public String getDependsOnJson() {
        return dependsOnJson;
    }

    public void setDependsOnJson(String dependsOnJson) {
        this.dependsOnJson = dependsOnJson;
    }

    public String getExecutionStageJson() {
        return executionStageJson;
    }

    public void setExecutionStageJson(String executionStageJson) {
        this.executionStageJson = executionStageJson;
    }

}
