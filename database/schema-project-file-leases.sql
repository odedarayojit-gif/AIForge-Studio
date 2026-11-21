-- ============================================================================
-- Migration: Create project_file_leases table
-- Description: Foundation for cross-task project file locking and fencing
-- Engine: PostgreSQL 14+
-- Safety: ON DELETE RESTRICT guarantees file lease rows and fencing generations
--         are NEVER deleted or cascaded when projects exist.
-- ============================================================================

CREATE TABLE IF NOT EXISTS project_file_leases (
    id BIGSERIAL PRIMARY KEY,
    project_id BIGINT NOT NULL,
    canonical_relative_path VARCHAR(1000) NOT NULL,
    task_id VARCHAR(64) NOT NULL DEFAULT '',
    worker_id VARCHAR(100) NOT NULL DEFAULT '',
    fencing_token BIGINT NOT NULL DEFAULT 0,
    state VARCHAR(32) NOT NULL DEFAULT 'RELEASED',
    acquired_at TIMESTAMPTZ,
    lease_expires_at TIMESTAMPTZ,
    last_write_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),

    CONSTRAINT fk_project_file_lease_project
        FOREIGN KEY (project_id)
        REFERENCES projects(id)
        ON DELETE RESTRICT,

    CONSTRAINT uk_project_file_lease
        UNIQUE (project_id, canonical_relative_path)
);

-- Index for lookup and row locking by project and canonical path
CREATE INDEX IF NOT EXISTS idx_file_lease_project_path
    ON project_file_leases (project_id, canonical_relative_path);

-- Index for querying active leases by task and worker
CREATE INDEX IF NOT EXISTS idx_file_lease_task_worker
    ON project_file_leases (task_id, worker_id);

-- Index for finding active/expired leases
CREATE INDEX IF NOT EXISTS idx_file_lease_expires_state
    ON project_file_leases (lease_expires_at, state);
