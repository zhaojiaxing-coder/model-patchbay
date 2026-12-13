SCHEMA = [
    """
    CREATE TABLE IF NOT EXISTS budgets (
        scope TEXT PRIMARY KEY,
        currency TEXT NOT NULL,
        limit_micros BIGINT NOT NULL,
        reserved_micros BIGINT NOT NULL DEFAULT 0,
        spent_micros BIGINT NOT NULL DEFAULT 0,
        updated_at TIMESTAMPTZ NOT NULL,
        CHECK (limit_micros >= 0),
        CHECK (reserved_micros >= 0),
        CHECK (spent_micros >= 0)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS attempts (
        request_id TEXT NOT NULL,
        attempt_no INTEGER NOT NULL,
        scope TEXT NOT NULL REFERENCES budgets(scope),
        provider TEXT NOT NULL,
        model TEXT NOT NULL,
        currency TEXT NOT NULL,
        reserved_micros BIGINT NOT NULL,
        settled_micros BIGINT,
        overage_micros BIGINT NOT NULL DEFAULT 0,
        status TEXT NOT NULL,
        usage_source TEXT,
        price_version TEXT,
        created_at TIMESTAMPTZ NOT NULL,
        updated_at TIMESTAMPTZ NOT NULL,
        PRIMARY KEY (request_id, attempt_no),
        CHECK (reserved_micros >= 0),
        CHECK (settled_micros IS NULL OR settled_micros >= 0),
        CHECK (overage_micros >= 0)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS request_traces (
        request_id TEXT PRIMARY KEY,
        session_id TEXT,
        task TEXT,
        route_reason TEXT,
        provider TEXT,
        model TEXT,
        prompt_version TEXT,
        status TEXT NOT NULL,
        total_cost_micros BIGINT NOT NULL DEFAULT 0,
        currency TEXT NOT NULL,
        latency_ms INTEGER,
        created_at TIMESTAMPTZ NOT NULL
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS idempotency_keys (
        scope TEXT NOT NULL,
        idempotency_key TEXT NOT NULL,
        request_id TEXT NOT NULL,
        status TEXT NOT NULL,
        response_json JSONB,
        created_at TIMESTAMPTZ NOT NULL,
        PRIMARY KEY (scope, idempotency_key)
    )
    """,
    "ALTER TABLE attempts ADD COLUMN IF NOT EXISTS overage_micros BIGINT NOT NULL DEFAULT 0",
    "ALTER TABLE budgets ADD COLUMN IF NOT EXISTS eval_input_hash TEXT",
    "ALTER TABLE attempts ADD COLUMN IF NOT EXISTS owner_id BIGINT",
    "CREATE INDEX IF NOT EXISTS idx_attempts_status ON attempts(status)",
]
