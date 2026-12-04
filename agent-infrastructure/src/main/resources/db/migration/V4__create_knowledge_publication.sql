CREATE TABLE knowledge_publication (
    revision bigint PRIMARY KEY,
    previous_revision bigint NOT NULL CHECK (previous_revision >= 0 AND revision = previous_revision + 1),
    version_id uuid NOT NULL REFERENCES document_version (id),
    approved_by uuid NOT NULL REFERENCES app_user (id),
    operation text NOT NULL CHECK (operation IN ('PUBLISH', 'ARCHIVE')),
    effective_range tstzrange NOT NULL CHECK (NOT isempty(effective_range) AND NOT lower_inf(effective_range)),
    request_fingerprint text NOT NULL,
    published_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (version_id, request_fingerprint)
);

CREATE TABLE document_release (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    document_id uuid NOT NULL,
    version_id uuid NOT NULL,
    space_id uuid NOT NULL,
    effective_range tstzrange NOT NULL CHECK (NOT isempty(effective_range) AND NOT lower_inf(effective_range)),
    introduced_revision bigint NOT NULL REFERENCES knowledge_publication (revision),
    retired_revision bigint REFERENCES knowledge_publication (revision),
    FOREIGN KEY (version_id, document_id, space_id) REFERENCES document_version (id, document_id, space_id),
    CHECK (retired_revision IS NULL OR retired_revision > introduced_revision),
    EXCLUDE USING gist (document_id WITH =, effective_range WITH &&) WHERE (retired_revision IS NULL)
);

CREATE INDEX document_release_scope_idx ON document_release USING gist (space_id, effective_range);

CREATE TABLE rule_release (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    rule_definition_id uuid NOT NULL,
    rule_version_id uuid NOT NULL,
    space_id uuid NOT NULL,
    effective_range tstzrange NOT NULL CHECK (NOT isempty(effective_range) AND NOT lower_inf(effective_range)),
    introduced_revision bigint NOT NULL REFERENCES knowledge_publication (revision),
    retired_revision bigint REFERENCES knowledge_publication (revision),
    FOREIGN KEY (rule_version_id, rule_definition_id, space_id) REFERENCES rule_version (id, rule_definition_id, space_id),
    CHECK (retired_revision IS NULL OR retired_revision > introduced_revision),
    EXCLUDE USING gist (rule_definition_id WITH =, effective_range WITH &&) WHERE (retired_revision IS NULL)
);

CREATE INDEX rule_release_scope_idx ON rule_release USING gist (space_id, effective_range);
