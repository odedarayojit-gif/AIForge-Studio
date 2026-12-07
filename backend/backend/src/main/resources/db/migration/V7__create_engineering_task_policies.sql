CREATE TABLE IF NOT EXISTS engineering_task_policies (
    policy_id VARCHAR(36) PRIMARY KEY,
    task_id VARCHAR(32) NOT NULL UNIQUE REFERENCES agent_tasks(task_id) ON DELETE CASCADE,
    project_id BIGINT NOT NULL REFERENCES projects(id) ON DELETE RESTRICT,
    created_by_user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    authorized_by_user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    policy_version INT NOT NULL DEFAULT 1,
    policy_hash VARCHAR(64) NOT NULL,
    allowed_paths_json TEXT NOT NULL,
    protected_paths_json TEXT NOT NULL,
    target_files_json TEXT NOT NULL,
    validation_profile VARCHAR(64) NOT NULL,
    validation_command VARCHAR(500) NOT NULL,
    max_fix_iterations INT NOT NULL,
    requires_approval BOOLEAN NOT NULL DEFAULT FALSE,
    allow_network BOOLEAN NOT NULL DEFAULT FALSE,
    allow_package_install BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    authorized_at TIMESTAMPTZ NOT NULL,
    audit_history_json TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_engineering_task_policies_project_id
    ON engineering_task_policies (project_id);
