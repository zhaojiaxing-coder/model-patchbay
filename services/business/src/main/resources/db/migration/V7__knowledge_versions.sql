CREATE TABLE kb_versions (
    version text PRIMARY KEY,
    manifest text NOT NULL,
    model text NOT NULL,
    dimension int NOT NULL CHECK (dimension > 0),
    state text NOT NULL CHECK (state IN ('BUILDING','VALIDATING','READY','ACTIVE','RETIRED','FAILED')),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE kb_builds (
    version text PRIMARY KEY REFERENCES kb_versions,
    total int NOT NULL CHECK (total>0),
    completed int NOT NULL DEFAULT 0 CHECK (completed BETWEEN 0 AND total),
    token uuid,
    lease_until timestamptz,
    failures int NOT NULL DEFAULT 0,
    error text
);
CREATE TABLE kb_chunks (
    version text REFERENCES kb_versions,
    doc text NOT NULL,
    ordinal int NOT NULL DEFAULT 0,
    digest text NOT NULL,
    PRIMARY KEY(version,doc,ordinal)
);
-- Plain PostgreSQL continues to run the non-vector profile.
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_available_extensions WHERE name='vector') THEN
        CREATE EXTENSION IF NOT EXISTS vector;
        ALTER TABLE kb_chunks ADD COLUMN embedding vector(512) NOT NULL;
    END IF;
END $$;
CREATE TABLE kb_active_version (
    singleton boolean PRIMARY KEY CHECK (singleton),
    version text REFERENCES kb_versions
);
INSERT INTO kb_active_version VALUES(true,null);
CREATE TABLE kb_nodes (node uuid PRIMARY KEY, expires timestamptz NOT NULL);
CREATE TABLE kb_ready (
    node uuid REFERENCES kb_nodes,
    version text REFERENCES kb_versions,
    PRIMARY KEY(node,version)
);
CREATE TABLE kb_publications (
    id bigserial PRIMARY KEY, previous text, version text REFERENCES kb_versions,
    participants uuid[] NOT NULL, published_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
ALTER TABLE outbox_events ALTER COLUMN job_id DROP NOT NULL,
    ADD COLUMN kb_version text REFERENCES kb_versions,
    ADD CONSTRAINT one_aggregate CHECK ((job_id IS NULL) <> (kb_version IS NULL)),
    ADD UNIQUE(kb_version,generation,event_type);
