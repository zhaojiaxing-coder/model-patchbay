CREATE TABLE sessions (
    id VARCHAR(64) PRIMARY KEY,
    status VARCHAR(32) NOT NULL,
    current_turn_id INTEGER NOT NULL DEFAULT 0,
    risk_streak INTEGER NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT ck_sessions_status CHECK (
        status IN ('ACTIVE', 'WAITING_USER', 'WAITING_CONFIRM', 'WAITING_HUMAN', 'CLOSED')
    ),
    CONSTRAINT ck_sessions_turn CHECK (current_turn_id >= 0),
    CONSTRAINT ck_sessions_risk CHECK (risk_streak >= 0)
);

CREATE TABLE turns (
    session_id VARCHAR(64) NOT NULL REFERENCES sessions (id) ON DELETE RESTRICT,
    turn_id INTEGER NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    business_trace_id VARCHAR(64),
    gateway_request_id VARCHAR(64),
    response_json TEXT,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (session_id, turn_id),
    CONSTRAINT uq_turns_idem UNIQUE (session_id, idempotency_key),
    CONSTRAINT ck_turns_status CHECK (status IN ('PROCESSING', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_turns_turn CHECK (turn_id > 0),
    CONSTRAINT ck_turns_response_json CHECK (
        response_json IS NULL OR response_json::jsonb IS NOT NULL
    )
);

CREATE TABLE messages (
    id VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    turn_id INTEGER NOT NULL,
    role VARCHAR(16) NOT NULL,
    content TEXT NOT NULL,
    action VARCHAR(32),
    gateway_request_id VARCHAR(64),
    business_trace_id VARCHAR(64),
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_messages_turn_role UNIQUE (session_id, turn_id, role),
    CONSTRAINT fk_messages_turn FOREIGN KEY (session_id, turn_id)
        REFERENCES turns (session_id, turn_id) ON DELETE RESTRICT,
    CONSTRAINT ck_messages_role CHECK (role IN ('user', 'assistant')),
    CONSTRAINT ck_messages_action CHECK (
        action IS NULL OR action IN ('ANSWER', 'CLARIFY', 'DRAFT_TICKET', 'HANDOFF', 'REFUSE')
    )
);

CREATE INDEX idx_messages_session_turn ON messages (session_id, turn_id, id);

CREATE TABLE tickets (
    id VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL REFERENCES sessions (id) ON DELETE RESTRICT,
    source_turn_id INTEGER NOT NULL,
    status VARCHAR(32) NOT NULL,
    operation VARCHAR(32) NOT NULL,
    issue_type VARCHAR(32) NOT NULL,
    order_id VARCHAR(64),
    fields_json TEXT NOT NULL,
    missing_fields_json TEXT NOT NULL DEFAULT '[]',
    risk_score NUMERIC(6, 4) NOT NULL DEFAULT 0.5,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_tickets_idem UNIQUE (session_id, operation, idempotency_key),
    CONSTRAINT fk_tickets_turn FOREIGN KEY (session_id, source_turn_id)
        REFERENCES turns (session_id, turn_id) ON DELETE RESTRICT,
    CONSTRAINT ck_tickets_status CHECK (status IN ('DRAFT', 'CONFIRMED', 'CANCELLED')),
    CONSTRAINT ck_tickets_risk CHECK (risk_score >= 0 AND risk_score <= 1),
    CONSTRAINT ck_tickets_fields_json CHECK (fields_json::jsonb IS NOT NULL),
    CONSTRAINT ck_tickets_missing_json CHECK (missing_fields_json::jsonb IS NOT NULL)
);

CREATE UNIQUE INDEX uq_tickets_order_issue
    ON tickets (session_id, issue_type, order_id)
    WHERE order_id IS NOT NULL;

CREATE INDEX idx_tickets_session_created ON tickets (session_id, created_at, id);

CREATE TABLE ticket_events (
    id VARCHAR(64) PRIMARY KEY,
    ticket_id VARCHAR(64) NOT NULL REFERENCES tickets (id) ON DELETE RESTRICT,
    event_type VARCHAR(32) NOT NULL,
    actor VARCHAR(32) NOT NULL,
    from_status VARCHAR(32),
    to_status VARCHAR(32),
    source_turn_id INTEGER,
    payload_json TEXT NOT NULL DEFAULT '{}',
    idempotency_key VARCHAR(255) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_ticket_events_idem UNIQUE (ticket_id, idempotency_key),
    CONSTRAINT ck_ticket_events_type CHECK (
        event_type IN ('CREATED', 'CONFIRMED', 'CANCELLED')
    ),
    CONSTRAINT ck_ticket_events_payload CHECK (payload_json::jsonb IS NOT NULL)
);

CREATE INDEX idx_ticket_events_ticket_created
    ON ticket_events (ticket_id, created_at, id);

CREATE TABLE handoffs (
    id VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL REFERENCES sessions (id) ON DELETE RESTRICT,
    source_turn_id INTEGER NOT NULL,
    state VARCHAR(32) NOT NULL,
    reason VARCHAR(255),
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_handoffs_idem UNIQUE (session_id, idempotency_key),
    CONSTRAINT fk_handoffs_turn FOREIGN KEY (session_id, source_turn_id)
        REFERENCES turns (session_id, turn_id) ON DELETE RESTRICT,
    CONSTRAINT ck_handoffs_state CHECK (state IN ('REQUESTED', 'CONNECTED', 'ENDED'))
);

CREATE UNIQUE INDEX uq_handoffs_active
    ON handoffs (session_id)
    WHERE state IN ('REQUESTED', 'CONNECTED');

CREATE INDEX idx_handoffs_session_created ON handoffs (session_id, created_at, id);

CREATE TABLE handoff_events (
    id VARCHAR(64) PRIMARY KEY,
    handoff_id VARCHAR(64) NOT NULL REFERENCES handoffs (id) ON DELETE RESTRICT,
    event_type VARCHAR(32) NOT NULL,
    actor VARCHAR(32) NOT NULL,
    from_state VARCHAR(32),
    to_state VARCHAR(32),
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT ck_handoff_events_type CHECK (
        event_type IN ('REQUESTED', 'CONNECTED', 'ENDED')
    )
);

CREATE INDEX idx_handoff_events_handoff_created
    ON handoff_events (handoff_id, created_at, id);
