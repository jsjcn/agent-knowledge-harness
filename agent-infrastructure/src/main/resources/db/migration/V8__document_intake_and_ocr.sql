ALTER TABLE chunk ADD COLUMN extraction text,
    ADD COLUMN ocr_confidence double precision CHECK (ocr_confidence BETWEEN 0 AND 100),
    ADD COLUMN anchor_region integer[] CHECK (cardinality(anchor_region) = 6);

ALTER TABLE document_version ADD COLUMN prepared_blocks jsonb;

CREATE TABLE document_intake (
    id uuid PRIMARY KEY,
    uploader text NOT NULL,
    upload_key text NOT NULL,
    fingerprint text NOT NULL,
    title text NOT NULL,
    filename text NOT NULL,
    byte_size bigint NOT NULL,
    object_key text NOT NULL UNIQUE,
    source jsonb,
    source_key text,
    reviewer text,
    status text NOT NULL CHECK (status IN ('STAGING','QUEUED','PROCESSING','REVIEW','CONFIRMING','FILED','FAILED')),
    attempts integer NOT NULL DEFAULT 0,
    lease_token uuid,
    lease_until timestamptz,
    blocks jsonb,
    suggestion jsonb,
    decision jsonb,
    decided_by text,
    decided_at timestamptz,
    filed_document uuid REFERENCES document (id),
    filed_version uuid REFERENCES document_version (id),
    error_code text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (uploader, upload_key),
    CHECK ((status = 'PROCESSING') = (lease_token IS NOT NULL AND lease_until IS NOT NULL))
);

CREATE INDEX document_intake_pending_idx ON document_intake (created_at)
    WHERE status IN ('QUEUED','PROCESSING');
CREATE INDEX document_intake_uploader_idx ON document_intake (uploader,created_at DESC);
CREATE INDEX document_intake_reviewer_idx ON document_intake (reviewer,created_at DESC) WHERE reviewer IS NOT NULL;

CREATE TABLE intake_source_mapping (
    source_key text PRIMARY KEY,
    trusted_uploader text NOT NULL,
    project_key text NOT NULL,
    saved_by text NOT NULL,
    saved_at timestamptz NOT NULL DEFAULT now()
);
