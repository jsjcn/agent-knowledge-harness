CREATE TABLE agent_task (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES app_user (id),
    project_key text REFERENCES knowledge_space (project_key),
    original_query text NOT NULL CHECK (length(original_query) BETWEEN 1 AND 500),
    as_of timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'NEEDS_INPUT', 'FAILED')),
    result_status text,
    publication_revision bigint CHECK (publication_revision >= 0),
    last_event_sequence bigint NOT NULL DEFAULT 0 CHECK (last_event_sequence >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);

CREATE TABLE agent_event (
    task_id uuid NOT NULL REFERENCES agent_task (id),
    sequence bigint NOT NULL CHECK (sequence > 0),
    node text NOT NULL,
    outcome text NOT NULL,
    elapsed_ms bigint NOT NULL CHECK (elapsed_ms >= 0),
    occurred_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (task_id, sequence)
);
