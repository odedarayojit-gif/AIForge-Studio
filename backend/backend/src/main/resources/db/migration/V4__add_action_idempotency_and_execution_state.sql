ALTER TABLE agent_task_actions
    ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);

ALTER TABLE agent_task_actions
    ADD COLUMN IF NOT EXISTS execution_state VARCHAR(32);

ALTER TABLE agent_task_actions
    ADD COLUMN IF NOT EXISTS action_target VARCHAR(255);

CREATE UNIQUE INDEX IF NOT EXISTS ux_agent_task_actions_task_idempotency_key
    ON agent_task_actions (task_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
