-- ============================================================================
-- AIForge Database Migration: V3__enforce_agent_tasks_project_restrict.sql
-- Description: Enforce explicit ON DELETE RESTRICT on fk_agent_tasks_project
-- Engine: PostgreSQL 14+
-- Safety: Preserves existing NULL project_id tasks; guarantees confdeltype = 'r'
-- ============================================================================

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_agent_tasks_project'
          AND conrelid = 'agent_tasks'::regclass
    ) THEN
        ALTER TABLE agent_tasks DROP CONSTRAINT fk_agent_tasks_project;
    END IF;

    ALTER TABLE agent_tasks
        ADD CONSTRAINT fk_agent_tasks_project
        FOREIGN KEY (project_id)
        REFERENCES projects(id)
        ON DELETE RESTRICT;
END $$;
