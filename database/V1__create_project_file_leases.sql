-- ============================================================================
-- AIForge Database Migration: V1__create_project_file_leases.sql
-- Description: Create project_file_leases table with explicit ON DELETE RESTRICT
-- Engine: PostgreSQL 14+
-- Safety: Preserves lease fencing generations; prohibits cascading project deletes.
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
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

-- Ensure foreign key constraint explicitly uses ON DELETE RESTRICT
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_project_file_lease_project'
          AND conrelid = 'project_file_leases'::regclass
    ) THEN
        ALTER TABLE project_file_leases DROP CONSTRAINT fk_project_file_lease_project;
    END IF;

    ALTER TABLE project_file_leases
        ADD CONSTRAINT fk_project_file_lease_project
        FOREIGN KEY (project_id)
        REFERENCES projects(id)
        ON DELETE RESTRICT;
END $$;

-- Unique constraint ensuring one lease row per project and canonical path
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'uk_project_file_lease'
          AND conrelid = 'project_file_leases'::regclass
    ) THEN
        ALTER TABLE project_file_leases
            ADD CONSTRAINT uk_project_file_lease
            UNIQUE (project_id, canonical_relative_path);
    END IF;
END $$;

-- Indexes for lookup and row locking
CREATE INDEX IF NOT EXISTS idx_file_lease_project_path
    ON project_file_leases (project_id, canonical_relative_path);

CREATE INDEX IF NOT EXISTS idx_file_lease_task_worker
    ON project_file_leases (task_id, worker_id);

CREATE INDEX IF NOT EXISTS idx_file_lease_expires_state
    ON project_file_leases (lease_expires_at, state);
