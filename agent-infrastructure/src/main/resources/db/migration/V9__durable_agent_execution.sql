ALTER TABLE agent_task
    ADD COLUMN scope_keys text[] NOT NULL DEFAULT '{}',
    ADD COLUMN scope_explicit boolean NOT NULL DEFAULT false,
    ADD COLUMN run_attempts integer NOT NULL DEFAULT 0 CHECK (run_attempts BETWEEN 0 AND 3),
    ADD COLUMN run_lease_until timestamptz,
    ADD CONSTRAINT agent_scope_keys_limit CHECK (cardinality(scope_keys) <= 3);

UPDATE agent_task SET run_lease_until=now() WHERE status='RUNNING';
CREATE INDEX agent_task_abandoned_run_idx ON agent_task (run_lease_until) WHERE status='RUNNING';
