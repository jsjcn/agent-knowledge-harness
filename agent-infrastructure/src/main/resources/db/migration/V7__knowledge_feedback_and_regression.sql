ALTER TABLE document_version ADD COLUMN source_url text;
ALTER TABLE document_version ADD COLUMN source_locator text;
ALTER TABLE document_version ADD COLUMN source_role text CHECK (source_role IN
    ('REFERENCE', 'PLAN', 'PROPOSAL', 'OBSERVATION', 'RELEASE'));

CREATE TABLE knowledge_feedback (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    task_id uuid NOT NULL REFERENCES agent_task(id),
    answer_version bigint NOT NULL,
    space_id uuid NOT NULL REFERENCES knowledge_space(id),
    author_id uuid NOT NULL REFERENCES app_user(id),
    evidence_id uuid REFERENCES chunk(id),
    category text NOT NULL CHECK (category IN
        ('CORRECT', 'INCOMPLETE', 'WRONG_PROJECT', 'WRONG_CITATION', 'STALE_KNOWLEDGE', 'OTHER')),
    comment text CHECK (length(comment) <= 1000),
    request_key text NOT NULL,
    resolved_revision bigint REFERENCES knowledge_publication(revision),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (task_id, author_id, request_key)
);
CREATE INDEX knowledge_feedback_space_idx ON knowledge_feedback(space_id, created_at DESC);

CREATE TABLE regression_case (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    space_id uuid NOT NULL,
    document_id uuid NOT NULL,
    source_version_id uuid NOT NULL,
    case_key text NOT NULL,
    question text NOT NULL CHECK (length(question) BETWEEN 1 AND 500),
    rule_key text,
    expected_status text NOT NULL,
    expected_amount numeric(18,6),
    expected_unit text,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (source_version_id, document_id, space_id) REFERENCES document_version(id,document_id,space_id),
    UNIQUE (source_version_id, case_key),
    CHECK ((expected_amount IS NULL) = (expected_unit IS NULL))
);
CREATE INDEX regression_case_document_idx ON regression_case(document_id, case_key);

CREATE TABLE regression_job (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    publication_revision bigint NOT NULL REFERENCES knowledge_publication(revision),
    case_id uuid NOT NULL REFERENCES regression_case(id),
    expected_version_id uuid NOT NULL REFERENCES document_version(id),
    phase text NOT NULL CHECK (phase IN ('BEFORE', 'AFTER')),
    snapshot_revision bigint NOT NULL CHECK (snapshot_revision >= 0),
    as_of timestamptz NOT NULL,
    expect_absent boolean NOT NULL DEFAULT false,
    due_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','PASSED','FAILED','ERROR')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    lease_token uuid,
    lease_until timestamptz,
    result jsonb,
    UNIQUE (publication_revision, case_id, phase),
    CHECK ((status = 'RUNNING') = (lease_token IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE INDEX regression_job_due_idx ON regression_job(due_at, publication_revision) WHERE status IN ('QUEUED','RUNNING');
