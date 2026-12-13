CREATE TABLE evaluation_jobs (
    job_id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL UNIQUE,
    submission_key VARCHAR(128) NOT NULL UNIQUE,
    job_type VARCHAR(32) NOT NULL CHECK (job_type IN ('gateway_compare', 'business_replay')),
    request_fingerprint CHAR(64) NOT NULL,
    frozen_config JSONB NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('QUEUED','RUNNING','RETRY_WAIT','CANCEL_REQUESTED','SUCCEEDED','FAILED','CANCELLED','BLOCKED_RECONCILIATION')),
    progress JSONB NOT NULL DEFAULT '{}'::jsonb,
    retry_count INTEGER NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_attempt_at TIMESTAMPTZ,
    last_error_code VARCHAR(80),
    last_error_message VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE outbox_events (
    event_id VARCHAR(36) PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL REFERENCES evaluation_jobs(job_id),
    generation INTEGER NOT NULL CHECK (generation >= 0),
    event_type VARCHAR(80) NOT NULL,
    routing_key VARCHAR(120) NOT NULL,
    payload JSONB NOT NULL,
    available_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    publish_attempts INTEGER NOT NULL DEFAULT 0 CHECK (publish_attempts >= 0),
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(job_id, generation, event_type)
);

CREATE INDEX ix_evaluation_jobs_status_attempt
    ON evaluation_jobs(status, next_attempt_at, created_at);
CREATE INDEX ix_outbox_events_pending
    ON outbox_events(available_at, created_at) WHERE published_at IS NULL;

CREATE TABLE evaluation_reports (
    job_id VARCHAR(36) PRIMARY KEY REFERENCES evaluation_jobs(job_id),
    schema_version INTEGER NOT NULL,
    report JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
