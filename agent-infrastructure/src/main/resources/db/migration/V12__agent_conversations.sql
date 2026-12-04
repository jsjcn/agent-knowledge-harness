CREATE TABLE agent_conversation (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES app_user(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    last_turn bigint NOT NULL DEFAULT 0 CHECK (last_turn >= 0),
    UNIQUE (id, user_id)
);

CREATE INDEX agent_conversation_owner_idx ON agent_conversation (user_id, updated_at DESC, id);

ALTER TABLE agent_task
    ADD COLUMN conversation_id uuid,
    ADD COLUMN turn_no bigint,
    ADD COLUMN context_requested boolean NOT NULL DEFAULT false,
    ADD COLUMN context_task_id uuid,
    ADD CONSTRAINT agent_task_conversation_owner_fk
        FOREIGN KEY (conversation_id, user_id) REFERENCES agent_conversation (id, user_id),
    ADD CONSTRAINT agent_task_conversation_turn_unique UNIQUE (conversation_id, turn_no),
    ADD CONSTRAINT agent_task_conversation_task_unique UNIQUE (conversation_id, id),
    ADD CONSTRAINT agent_task_context_conversation_fk
        FOREIGN KEY (conversation_id, context_task_id) REFERENCES agent_task (conversation_id, id),
    ADD CONSTRAINT agent_task_conversation_fields_check CHECK (
        (conversation_id IS NULL AND turn_no IS NULL AND NOT context_requested AND context_task_id IS NULL)
        OR (conversation_id IS NOT NULL AND turn_no IS NOT NULL AND turn_no > 0
            AND (context_requested OR context_task_id IS NULL))
    );
