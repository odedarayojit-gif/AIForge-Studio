ALTER TABLE agent_tasks
    ADD COLUMN IF NOT EXISTS task_type VARCHAR(64);

ALTER TABLE agent_tasks
    ADD COLUMN IF NOT EXISTS parent_task_id VARCHAR(32);

ALTER TABLE agent_tasks
    ADD COLUMN IF NOT EXISTS depends_on_json TEXT;

ALTER TABLE agent_tasks
    ADD COLUMN IF NOT EXISTS execution_stage_json TEXT;

CREATE INDEX IF NOT EXISTS idx_agent_tasks_parent_task_id
    ON agent_tasks (parent_task_id);

CREATE TABLE IF NOT EXISTS approval_requests (
    approval_id VARCHAR(36) PRIMARY KEY,
    task_id VARCHAR(32) NOT NULL REFERENCES agent_tasks(task_id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    action_type VARCHAR(100) NOT NULL,
    resource_or_destination VARCHAR(500) NOT NULL,
    action_preview TEXT NOT NULL,
    payload_hash VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    risk_level VARCHAR(16) NOT NULL,
    policy_name VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    nonce_hash VARCHAR(64) NOT NULL,
    second_nonce_hash VARCHAR(64),
    confirmation_step INT NOT NULL DEFAULT 0,
    required_confirmations INT NOT NULL DEFAULT 1,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    decided_at TIMESTAMPTZ,
    decided_by_user_id BIGINT,
    decision_note VARCHAR(500),
    audit_history_json TEXT NOT NULL,
    execution_state VARCHAR(32),
    executing_worker_id VARCHAR(100),
    version BIGINT NOT NULL DEFAULT 0
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_approval_requests_task_idempotency
    ON approval_requests (task_id, idempotency_key);

CREATE INDEX IF NOT EXISTS idx_approval_requests_task_status
    ON approval_requests (task_id, status);

CREATE INDEX IF NOT EXISTS idx_approval_requests_user_status
    ON approval_requests (user_id, status);
