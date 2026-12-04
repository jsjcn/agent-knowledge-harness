ALTER TABLE app_user ADD COLUMN password_hash text;

CREATE TABLE document (
    id uuid PRIMARY KEY,
    space_id uuid NOT NULL REFERENCES knowledge_space (id),
    created_by uuid NOT NULL REFERENCES app_user (id),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, space_id)
);

CREATE TABLE document_version (
    id uuid PRIMARY KEY,
    document_id uuid NOT NULL,
    space_id uuid NOT NULL,
    version_no integer NOT NULL CHECK (version_no > 0),
    previous_version_id uuid,
    created_by uuid NOT NULL REFERENCES app_user (id),
    upload_key text NOT NULL,
    upload_fingerprint text NOT NULL,
    title text NOT NULL,
    original_filename text NOT NULL,
    media_type text NOT NULL,
    byte_size bigint NOT NULL CHECK (byte_size > 0),
    sha256 char(64) NOT NULL,
    object_key text NOT NULL UNIQUE,
    authority text NOT NULL CHECK (authority IN ('OFFICIAL_POLICY', 'APPROVED_REFERENCE', 'MEETING_NOTE', 'CHAT_LOG')),
    ingest_status text NOT NULL CHECK (ingest_status IN ('STAGING', 'UPLOADED', 'PROCESSING', 'READY', 'FAILED')),
    review_status text NOT NULL DEFAULT 'DRAFT' CHECK (review_status IN ('DRAFT', 'PENDING', 'APPROVED', 'REJECTED')),
    chunk_count integer NOT NULL DEFAULT 0 CHECK (chunk_count >= 0),
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count BETWEEN 0 AND 3),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lease_token uuid,
    lease_until timestamptz,
    error_code text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (document_id, version_no),
    UNIQUE (id, space_id),
    UNIQUE (id, document_id, space_id),
    UNIQUE (created_by, upload_key),
    FOREIGN KEY (document_id, space_id) REFERENCES document (id, space_id),
    FOREIGN KEY (previous_version_id, document_id, space_id) REFERENCES document_version (id, document_id, space_id),
    CHECK (review_status = 'DRAFT' OR ingest_status = 'READY'),
    CHECK ((ingest_status = 'PROCESSING') = (lease_token IS NOT NULL AND lease_until IS NOT NULL))
);

CREATE INDEX document_version_ingest_idx ON document_version (next_attempt_at, created_at)
    WHERE ingest_status IN ('UPLOADED', 'PROCESSING');

CREATE TABLE document_ingest_event (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    version_id uuid NOT NULL REFERENCES document_version (id),
    event_type text NOT NULL,
    detail_code text,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX document_ingest_event_version_idx ON document_ingest_event (version_id, seq);

CREATE TABLE chunk (
    id uuid PRIMARY KEY,
    version_id uuid NOT NULL,
    space_id uuid NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    content text NOT NULL CHECK (btrim(content) <> ''),
    page_number integer CHECK (page_number > 0),
    section text,
    line_start integer CHECK (line_start > 0),
    line_end integer,
    paragraph_number integer CHECK (paragraph_number > 0),
    embedding_model_key text NOT NULL,
    embedding vector(1024) NOT NULL,
    search_vector tsvector NOT NULL,
    FOREIGN KEY (version_id, space_id) REFERENCES document_version (id, space_id),
    UNIQUE (id, version_id, space_id),
    UNIQUE (version_id, ordinal),
    CHECK ((line_start IS NULL AND line_end IS NULL) OR (line_start IS NOT NULL AND line_end >= line_start))
);

CREATE INDEX chunk_search_vector_idx ON chunk USING gin (search_vector);
CREATE INDEX chunk_space_model_idx ON chunk (space_id, embedding_model_key);

CREATE TABLE rule_definition (
    id uuid PRIMARY KEY,
    space_id uuid NOT NULL REFERENCES knowledge_space (id),
    rule_key text NOT NULL,
    unit text NOT NULL,
    allow_global_fallback boolean NOT NULL DEFAULT false,
    UNIQUE (space_id, rule_key),
    UNIQUE (id, space_id, unit)
);

CREATE TABLE rule_version (
    id uuid PRIMARY KEY,
    rule_definition_id uuid NOT NULL,
    space_id uuid NOT NULL,
    source_version_id uuid NOT NULL,
    source_chunk_id uuid NOT NULL,
    amount numeric(18,6) NOT NULL CHECK (amount >= 0),
    unit text NOT NULL,
    review_status text NOT NULL DEFAULT 'PENDING' CHECK (review_status IN ('PENDING', 'APPROVED', 'REJECTED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (rule_definition_id, space_id, unit) REFERENCES rule_definition (id, space_id, unit),
    FOREIGN KEY (source_chunk_id, source_version_id, space_id) REFERENCES chunk (id, version_id, space_id),
    UNIQUE (id, rule_definition_id, space_id),
    UNIQUE (source_version_id, rule_definition_id, amount)
);
