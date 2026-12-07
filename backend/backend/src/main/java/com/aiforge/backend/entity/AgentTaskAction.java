
package com.aiforge.backend.entity;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(
        name = "agent_task_actions",
        indexes = {
                @Index(
                        name = "idx_agent_task_actions_task",
                        columnList = "task_id"
                ),
                @Index(
                        name = "idx_agent_task_actions_task_time",
                        columnList = "task_id,created_at"
                )
        }
)
public class AgentTaskAction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "task_id", nullable = false)
    private AgentTask task;

    @Column(nullable = false)
    private int attempt;

    @Column(name = "step_number", nullable = false)
    private int step;

    @Column(nullable = false)
    private boolean completed;

    @Column(name = "tool_name", nullable = false, length = 100)
    private String tool;

    @Column(name = "action_name", nullable = false, length = 100)
    private String action;

    @Column(nullable = false)
    private boolean successful;

    @Column(name = "result_status", length = 100)
    private String resultStatus;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "execution_state", length = 32)
    private String executionState;

    @Column(name = "action_target", length = 255)
    private String target;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public AgentTaskAction() {
    }

    public Long getId() {
        return id;
    }

    public AgentTask getTask() {
        return task;
    }

    public void setTask(AgentTask task) {
        this.task = task;
    }

    public int getAttempt() {
        return attempt;
    }

    public void setAttempt(int attempt) {
        this.attempt = attempt;
    }

    public int getStep() {
        return step;
    }

    public void setStep(int step) {
        this.step = step;
    }

    public boolean isCompleted() {
        return completed;
    }

    public void setCompleted(boolean completed) {
        this.completed = completed;
    }

    public String getTool() {
        return tool;
    }

    public void setTool(String tool) {
        this.tool = tool;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public boolean isSuccessful() {
        return successful;
    }

    public void setSuccessful(boolean successful) {
        this.successful = successful;
    }

    public String getResultStatus() {
        return resultStatus;
    }

    public void setResultStatus(String resultStatus) {
        this.resultStatus = resultStatus;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getExecutionState() {
        return executionState;
    }

    public void setExecutionState(String executionState) {
        this.executionState = executionState;
    }

    public String getTarget() {
        return target;
    }

    public void setTarget(String target) {
        this.target = target;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
