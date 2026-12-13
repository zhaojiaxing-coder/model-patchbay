-- Existing and interactive sessions have no creation key.
ALTER TABLE sessions
    ADD COLUMN creation_key VARCHAR(64) UNIQUE,
    ADD COLUMN creation_input_hash VARCHAR(64),
    ADD CONSTRAINT ck_session_creation_identity CHECK (
        (creation_key IS NULL) = (creation_input_hash IS NULL)
    );
