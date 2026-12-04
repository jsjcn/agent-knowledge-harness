ALTER TABLE agent_task DROP CONSTRAINT agent_task_status_check;
ALTER TABLE agent_task ADD CONSTRAINT agent_task_status_check CHECK (status IN
  ('RUNNING', 'COMPLETED', 'NEEDS_INPUT', 'FAILED', 'WAITING_CLARIFICATION', 'WAITING_CONFIRMATION'));
ALTER TABLE agent_task ADD COLUMN state_version bigint NOT NULL DEFAULT 0 CHECK (state_version >= 0);
ALTER TABLE agent_task ADD COLUMN checkpoint jsonb;
ALTER TABLE agent_task ADD COLUMN result jsonb;
ALTER TABLE agent_task ADD COLUMN current_followup_id uuid;

CREATE TABLE agent_followup (
    id uuid PRIMARY KEY,
    task_id uuid NOT NULL REFERENCES agent_task(id),
    kind text NOT NULL CHECK (kind IN ('CLARIFICATION', 'CONFIRMATION', 'MATERIAL')),
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    prompt text NOT NULL,
    assignee_id uuid REFERENCES app_user(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL DEFAULT now() + interval '48 hours'
);

ALTER TABLE agent_task ADD FOREIGN KEY (current_followup_id) REFERENCES agent_followup(id);
CREATE INDEX agent_followup_open_idx ON agent_followup(assignee_id, created_at) WHERE status = 'OPEN';

CREATE TABLE agent_input_receipt (
    task_id uuid NOT NULL REFERENCES agent_task(id),
    actor_id uuid NOT NULL REFERENCES app_user(id),
    request_key text NOT NULL,
    fingerprint text NOT NULL,
    action text NOT NULL,
    reason text,
    followup_id uuid NOT NULL REFERENCES agent_followup(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (task_id, actor_id, request_key)
);

ALTER TABLE rule_version ADD COLUMN evidence_role text NOT NULL DEFAULT 'PROPOSED'
    CHECK (evidence_role IN ('PROPOSED', 'OBSERVED'));
