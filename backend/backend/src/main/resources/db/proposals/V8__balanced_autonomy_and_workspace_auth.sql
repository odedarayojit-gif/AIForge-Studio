-- Proposed V8 migration for Balanced Autonomy and Workspace Session Task Authorization.
-- Not auto-executed against production; apply via DatabaseMigrationRunner when scheduled.

ALTER TABLE users
    ADD COLUMN IF NOT EXISTS autonomy_mode VARCHAR(32) NOT NULL DEFAULT 'BALANCED_AUTONOMY';

ALTER TABLE agent_tasks
    ADD COLUMN IF NOT EXISTS autonomy_mode VARCHAR(32) NOT NULL DEFAULT 'BALANCED_AUTONOMY',
    ADD COLUMN IF NOT EXISTS workspace_session_id VARCHAR(64),
    ADD COLUMN IF NOT EXISTS lifecycle_stage VARCHAR(64);

CREATE TABLE IF NOT EXISTS workspace_sessions (
    session_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_workspace_sessions_user_active
    ON workspace_sessions (user_id, active);
