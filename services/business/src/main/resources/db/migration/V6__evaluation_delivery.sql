ALTER TABLE evaluation_jobs
    ADD COLUMN generation integer NOT NULL DEFAULT 0 CHECK (generation >= 0),
    ADD COLUMN claim_no integer NOT NULL DEFAULT 0 CHECK (claim_no >= 0),
    ADD COLUMN claim_token uuid,
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN request_id varchar(128),
    ADD CONSTRAINT ck_job_owner CHECK (
        (status IN ('RUNNING','CANCEL_REQUESTED')) = (claim_token IS NOT NULL)
        AND (claim_token IS NULL) = (lease_until IS NULL)
    );
CREATE INDEX ix_job_expiry ON evaluation_jobs(lease_until) WHERE lease_until IS NOT NULL;
ALTER TABLE outbox_events ADD COLUMN publish_token uuid, ADD COLUMN suspended_at timestamptz;

CREATE TABLE evaluation_job_events (
    id bigserial PRIMARY KEY,
    job_id varchar(36) NOT NULL REFERENCES evaluation_jobs(job_id),
    status varchar(32) NOT NULL,
    generation integer NOT NULL,
    claim_no integer NOT NULL,
    reason_code varchar(80),
    request_id varchar(128),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX ix_job_history ON evaluation_job_events(job_id,id);
CREATE FUNCTION evaluation_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' OR OLD.status IS DISTINCT FROM NEW.status THEN
        INSERT INTO evaluation_job_events(job_id,status,generation,claim_no,reason_code,request_id)
        VALUES (NEW.job_id,NEW.status,NEW.generation,NEW.claim_no,NEW.last_error_code,NEW.request_id);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER job_history AFTER INSERT OR UPDATE OF status ON evaluation_jobs
    FOR EACH ROW EXECUTE FUNCTION evaluation_history();

CREATE TABLE evaluation_results (
    job_id varchar(36) NOT NULL REFERENCES evaluation_jobs(job_id),
    conversation_id varchar(160) NOT NULL,
    turn_id integer NOT NULL,
    observation jsonb NOT NULL,
    PRIMARY KEY(job_id,conversation_id,turn_id)
);
