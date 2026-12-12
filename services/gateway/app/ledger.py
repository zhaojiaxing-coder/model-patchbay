from __future__ import annotations

from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

from psycopg.rows import dict_row
from psycopg.types.json import Jsonb
from psycopg_pool import ConnectionPool

from .enums import AttemptStatus
from .money import as_float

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
    "CREATE INDEX IF NOT EXISTS idx_attempts_status ON attempts(status)",
]


class LedgerError(Exception):
    pass


class InsufficientBudget(LedgerError):
    pass


class AttemptNotFound(LedgerError):
    pass


class AttemptStateError(LedgerError):
    pass


class CurrencyMismatch(LedgerError):
    pass


@dataclass(frozen=True)
class Attempt:
    request_id: str
    attempt_no: int
    scope: str
    provider: str
    model: str
    currency: str
    reserved_micros: int
    settled_micros: int | None
    overage_micros: int
    status: str
    usage_source: str | None
    price_version: str | None


def _now() -> datetime:
    return datetime.now(UTC)


class Ledger:
    """PostgreSQL budget ledger.

    Amounts are stored as integer micro-units. All writes take a row lock on
    the budget first, then on the attempt, so reserve/settle/release share a
    consistent lock order and cannot oversell a budget.

    Settlement never exceeds the reserved amount: any excess is recorded in
    ``overage_micros`` for reconciliation instead of driving the budget negative.
    """

    def __init__(
        self,
        database_url: str,
        *,
        pool_min_size: int = 1,
        pool_max_size: int = 10,
    ) -> None:
        self.database_url = database_url
        self.pool = ConnectionPool(
            conninfo=database_url,
            min_size=pool_min_size,
            max_size=pool_max_size,
            kwargs={"row_factory": dict_row},
            open=True,
        )
        self._init_schema()

    def close(self) -> None:
        self.pool.close()

    def _init_schema(self) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                for statement in SCHEMA:
                    conn.execute(statement)

    def ensure_budget(self, scope: str, limit_micros: int, currency: str) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                conn.execute(
                    "INSERT INTO budgets(scope, currency, limit_micros, updated_at) "
                    "VALUES (%s, %s, %s, %s) ON CONFLICT (scope) DO NOTHING",
                    (scope, currency, limit_micros, _now()),
                )

    def scope_exists(self, scope: str) -> bool:
        with self.pool.connection() as conn:
            row = conn.execute(
                "SELECT 1 FROM budgets WHERE scope = %s", (scope,)
            ).fetchone()
            return row is not None

    def reserve(
        self,
        *,
        scope: str,
        request_id: str,
        attempt_no: int,
        provider: str,
        model: str,
        amount_micros: int,
        currency: str,
        price_version: str | None = None,
    ) -> Attempt:
        if amount_micros <= 0:
            raise ValueError("amount_micros must be positive")

        with self.pool.connection() as conn:
            with conn.transaction():
                budget = conn.execute(
                    "SELECT * FROM budgets WHERE scope = %s FOR UPDATE",
                    (scope,),
                ).fetchone()
                if budget is None:
                    raise LedgerError(f"budget scope not initialized: {scope}")
                if budget["currency"] != currency:
                    raise CurrencyMismatch(
                        f"scope {scope} uses {budget['currency']}, got {currency}"
                    )

                existing = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                if existing is not None:
                    return self._to_attempt(existing)

                available = (
                    budget["limit_micros"]
                    - budget["reserved_micros"]
                    - budget["spent_micros"]
                )
                if amount_micros > available:
                    raise InsufficientBudget(
                        f"scope {scope}: requested {amount_micros}, available {available}"
                    )

                now = _now()
                conn.execute(
                    "UPDATE budgets SET reserved_micros = reserved_micros + %s, "
                    "updated_at = %s WHERE scope = %s",
                    (amount_micros, now, scope),
                )
                conn.execute(
                    "INSERT INTO attempts("
                    "request_id, attempt_no, scope, provider, model, currency, "
                    "reserved_micros, settled_micros, overage_micros, status, "
                    "usage_source, price_version, created_at, updated_at"
                    ") VALUES (%s, %s, %s, %s, %s, %s, %s, NULL, 0, 'RESERVED', "
                    "NULL, %s, %s, %s)",
                    (
                        request_id,
                        attempt_no,
                        scope,
                        provider,
                        model,
                        currency,
                        amount_micros,
                        price_version,
                        now,
                        now,
                    ),
                )
                row = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                return self._to_attempt(row)

    def settle(
        self,
        *,
        request_id: str,
        attempt_no: int,
        actual_micros: int,
        usage_source: str,
        trace: dict[str, Any] | None = None,
    ) -> Attempt:
        if actual_micros < 0:
            raise ValueError("actual_micros must be non-negative")

        with self.pool.connection() as conn:
            with conn.transaction():
                info = conn.execute(
                    "SELECT scope FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                if info is None:
                    raise AttemptNotFound(f"attempt {request_id}/{attempt_no}")

                conn.execute(
                    "SELECT scope FROM budgets WHERE scope = %s FOR UPDATE",
                    (info["scope"],),
                )
                attempt = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s FOR UPDATE",
                    (request_id, attempt_no),
                ).fetchone()
                if attempt["status"] == AttemptStatus.SETTLED:
                    return self._to_attempt(attempt)
                if attempt["status"] not in (AttemptStatus.RESERVED, AttemptStatus.UNKNOWN):
                    raise AttemptStateError(
                        f"cannot settle attempt in status {attempt['status']}"
                    )

                billable = min(actual_micros, attempt["reserved_micros"])
                overage = actual_micros - billable
                now = _now()
                conn.execute(
                    "UPDATE attempts SET status = 'SETTLED', settled_micros = %s, "
                    "overage_micros = %s, usage_source = %s, updated_at = %s "
                    "WHERE request_id = %s AND attempt_no = %s",
                    (actual_micros, overage, usage_source, now, request_id, attempt_no),
                )
                conn.execute(
                    "UPDATE budgets SET reserved_micros = reserved_micros - %s, "
                    "spent_micros = spent_micros + %s, updated_at = %s WHERE scope = %s",
                    (attempt["reserved_micros"], billable, now, attempt["scope"]),
                )
                if trace is not None:
                    self._insert_trace(conn, request_id, trace)
                row = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                return self._to_attempt(row)

    def mark_unknown(
        self,
        *,
        request_id: str,
        attempt_no: int,
        trace: dict[str, Any] | None = None,
    ) -> Attempt:
        with self.pool.connection() as conn:
            with conn.transaction():
                info = conn.execute(
                    "SELECT scope FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                if info is None:
                    raise AttemptNotFound(f"attempt {request_id}/{attempt_no}")
                conn.execute(
                    "SELECT scope FROM budgets WHERE scope = %s FOR UPDATE",
                    (info["scope"],),
                )
                attempt = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s FOR UPDATE",
                    (request_id, attempt_no),
                ).fetchone()
                if attempt["status"] == AttemptStatus.SETTLED:
                    return self._to_attempt(attempt)
                conn.execute(
                    "UPDATE attempts SET status = 'UNKNOWN', updated_at = %s "
                    "WHERE request_id = %s AND attempt_no = %s",
                    (_now(), request_id, attempt_no),
                )
                if trace is not None:
                    self._insert_trace(conn, request_id, trace)
                row = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                return self._to_attempt(row)

    def release(self, *, request_id: str, attempt_no: int) -> Attempt:
        with self.pool.connection() as conn:
            with conn.transaction():
                info = conn.execute(
                    "SELECT scope FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                if info is None:
                    raise AttemptNotFound(f"attempt {request_id}/{attempt_no}")
                conn.execute(
                    "SELECT scope FROM budgets WHERE scope = %s FOR UPDATE",
                    (info["scope"],),
                )
                attempt = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s FOR UPDATE",
                    (request_id, attempt_no),
                ).fetchone()
                if attempt["status"] == AttemptStatus.RELEASED:
                    return self._to_attempt(attempt)
                if attempt["status"] not in (AttemptStatus.RESERVED, AttemptStatus.UNKNOWN):
                    raise AttemptStateError(
                        f"cannot release attempt in status {attempt['status']}"
                    )

                now = _now()
                conn.execute(
                    "UPDATE attempts SET status = 'RELEASED', updated_at = %s "
                    "WHERE request_id = %s AND attempt_no = %s",
                    (now, request_id, attempt_no),
                )
                conn.execute(
                    "UPDATE budgets SET reserved_micros = reserved_micros - %s, "
                    "updated_at = %s WHERE scope = %s",
                    (attempt["reserved_micros"], now, attempt["scope"]),
                )
                row = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                return self._to_attempt(row)

    def balance(self, scope: str) -> dict:
        with self.pool.connection() as conn:
            row = conn.execute(
                "SELECT * FROM budgets WHERE scope = %s", (scope,)
            ).fetchone()
            if row is None:
                raise LedgerError(f"budget scope not initialized: {scope}")
            available = (
                row["limit_micros"] - row["reserved_micros"] - row["spent_micros"]
            )
            return {
                "scope": row["scope"],
                "currency": row["currency"],
                "limit": as_float(row["limit_micros"]),
                "reserved": as_float(row["reserved_micros"]),
                "spent": as_float(row["spent_micros"]),
                "available": as_float(available),
            }

    def recover_open_attempts(self) -> list[Attempt]:
        with self.pool.connection() as conn:
            rows = conn.execute(
                "SELECT * FROM attempts WHERE status IN ('RESERVED', 'UNKNOWN') "
                "ORDER BY created_at"
            ).fetchall()
            return [self._to_attempt(row) for row in rows]

    def claim_idempotency(
        self, *, scope: str, idempotency_key: str, request_id: str
    ) -> tuple[bool, dict | None]:
        with self.pool.connection() as conn:
            with conn.transaction():
                inserted = conn.execute(
                    "INSERT INTO idempotency_keys("
                    "scope, idempotency_key, request_id, status, response_json, created_at"
                    ") VALUES (%s, %s, %s, 'in_progress', NULL, %s) "
                    "ON CONFLICT (scope, idempotency_key) DO NOTHING RETURNING request_id",
                    (scope, idempotency_key, request_id, _now()),
                ).fetchone()
                if inserted is not None:
                    return True, None
                existing = conn.execute(
                    "SELECT * FROM idempotency_keys "
                    "WHERE scope = %s AND idempotency_key = %s",
                    (scope, idempotency_key),
                ).fetchone()
                return False, existing

    def complete_idempotency(
        self, *, scope: str, idempotency_key: str, response_json: dict[str, Any]
    ) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                conn.execute(
                    "UPDATE idempotency_keys SET status = 'completed', "
                    "response_json = %s WHERE scope = %s AND idempotency_key = %s",
                    (Jsonb(response_json), scope, idempotency_key),
                )

    def fail_idempotency(self, *, scope: str, idempotency_key: str) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                conn.execute(
                    "DELETE FROM idempotency_keys "
                    "WHERE scope = %s AND idempotency_key = %s",
                    (scope, idempotency_key),
                )

    def save_trace(
        self,
        *,
        request_id: str,
        session_id: str | None,
        task: str | None,
        route_reason: str | None,
        provider: str | None,
        model: str | None,
        prompt_version: str | None,
        status: str,
        total_cost_micros: int,
        currency: str,
        latency_ms: int | None,
    ) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                self._insert_trace(
                    conn,
                    request_id,
                    {
                        "session_id": session_id,
                        "task": task,
                        "route_reason": route_reason,
                        "provider": provider,
                        "model": model,
                        "prompt_version": prompt_version,
                        "status": status,
                        "total_cost_micros": total_cost_micros,
                        "currency": currency,
                        "latency_ms": latency_ms,
                    },
                )

    def get_trace(self, request_id: str) -> dict | None:
        with self.pool.connection() as conn:
            row = conn.execute(
                "SELECT * FROM request_traces WHERE request_id = %s", (request_id,)
            ).fetchone()
            if row is None:
                return None
            return {
                "request_id": row["request_id"],
                "session_id": row["session_id"],
                "task": row["task"],
                "route_reason": row["route_reason"],
                "provider": row["provider"],
                "model": row["model"],
                "prompt_version": row["prompt_version"],
                "status": row["status"],
                "total_cost": as_float(row["total_cost_micros"]),
                "currency": row["currency"],
                "latency_ms": row["latency_ms"],
                "created_at": row["created_at"].isoformat(),
            }

    @staticmethod
    def _insert_trace(conn, request_id: str, trace: dict[str, Any]) -> None:
        conn.execute(
            "INSERT INTO request_traces("
            "request_id, session_id, task, route_reason, provider, model, "
            "prompt_version, status, total_cost_micros, currency, latency_ms, created_at"
            ") VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) "
            "ON CONFLICT (request_id) DO UPDATE SET "
            "status = EXCLUDED.status, total_cost_micros = EXCLUDED.total_cost_micros, "
            "latency_ms = EXCLUDED.latency_ms",
            (
                request_id,
                trace.get("session_id"),
                trace.get("task"),
                trace.get("route_reason"),
                trace.get("provider"),
                trace.get("model"),
                trace.get("prompt_version"),
                trace.get("status"),
                trace.get("total_cost_micros", 0),
                trace.get("currency"),
                trace.get("latency_ms"),
                _now(),
            ),
        )

    @staticmethod
    def _to_attempt(row: dict) -> Attempt:
        return Attempt(
            request_id=row["request_id"],
            attempt_no=row["attempt_no"],
            scope=row["scope"],
            provider=row["provider"],
            model=row["model"],
            currency=row["currency"],
            reserved_micros=row["reserved_micros"],
            settled_micros=row["settled_micros"],
            overage_micros=row["overage_micros"],
            status=row["status"],
            usage_source=row["usage_source"],
            price_version=row["price_version"],
        )
