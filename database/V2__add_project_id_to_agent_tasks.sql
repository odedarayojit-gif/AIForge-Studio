-- ============================================================================
-- AIForge Database Migration: V2__add_project_id_to_agent_tasks.sql
-- Description: Add nullable project_id foreign key to agent_tasks table
-- Engine: PostgreSQL 14+
-- Safety: Preserves existing non-project tasks (nullable); ON DELETE RESTRICT prevents cascading project deletes.
-- ============================================================================

ALTER TABLE agent_tasks ADD COLUMN IF NOT EXISTS project_id BIGINT;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_agent_tasks_project'
          AND conrelid = 'agent_tasks'::regclass
    ) THEN
        ALTER TABLE agent_tasks
            ADD CONSTRAINT fk_agent_tasks_project
            FOREIGN KEY (project_id)
            REFERENCES projects(id)
            ON DELETE RESTRICT;
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_agent_tasks_project_id ON agent_tasks(project_id);
CREATE INDEX IF NOT EXISTS idx_agent_tasks_user_project ON agent_tasks(user_id, project_id);
