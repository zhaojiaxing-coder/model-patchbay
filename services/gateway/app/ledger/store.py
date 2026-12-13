from __future__ import annotations

from collections.abc import Iterator
from contextlib import ExitStack, contextmanager
from dataclasses import dataclass
from datetime import UTC, datetime
from secrets import randbits
from time import perf_counter
from typing import Any

from psycopg import Connection
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

from app.enums import AttemptStatus
from app.ledger.money import as_float
from app.ledger.schema import SCHEMA
from app.schemas import ChatResponse
from app.telemetry import LOCK_WAIT, POOL_WAIT, tracer

from . import idempotency, traces


class LedgerError(Exception):
    pass


class InsufficientBudget(LedgerError):
    pass


class AttemptNotFound(LedgerError):
    pass


class AttemptStateError(LedgerError):
    pass


class DuplicateRequest(LedgerError):
    def __init__(self, previous: dict[str, Any]):
        self.previous = previous
        super().__init__("duplicate request")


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
        # One session per ledger, independent of pool recycling and request duration.
        self._owner_id = randbits(63)
        with ExitStack() as cleanup:
            cleanup.callback(self.pool.close)
            self._init_schema()
            self._owner = Connection.connect(database_url, autocommit=True)
            cleanup.callback(self._owner.close)
            if not self._owner.execute(
                "SELECT pg_try_advisory_lock(%s)", (self._owner_id,)
            ).fetchone()[0]:
                raise LedgerError("ledger owner lock unavailable")
            cleanup.pop_all()

    def close(self) -> None:
        self.pool.close()
        self._owner.close()

    def _init_schema(self) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                # Serialize concurrent cold starts, including additive schema upgrades.
                conn.execute("SELECT pg_advisory_xact_lock(-781041122)")
                for statement in SCHEMA:
                    conn.execute(statement)

    def ensure_budget(
        self, scope: str, limit_micros: int, currency: str, *, eval_input_hash: str | None = None
    ) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                conn.execute(
                    "INSERT INTO budgets(scope, currency, limit_micros, "
                    "updated_at, eval_input_hash) "
                    "VALUES (%s, %s, %s, %s, %s) ON CONFLICT (scope) DO NOTHING",
                    (scope, currency, limit_micros, _now(), eval_input_hash),
                )
                if (
                    eval_input_hash is not None
                    and not conn.execute(
                        "SELECT 1 FROM budgets WHERE scope=%s AND eval_input_hash=%s",
                        (scope, eval_input_hash),
                    ).fetchone()
                ):
                    raise ValueError("evaluation input changed, use a new run ID")

    def scope_exists(self, scope: str) -> bool:
        with self.pool.connection() as conn:
            row = conn.execute("SELECT 1 FROM budgets WHERE scope = %s", (scope,)).fetchone()
            return row is not None

    @contextmanager
    def _connection(self) -> Iterator[Connection]:
        started = perf_counter()
        with self.pool.connection() as conn:
            POOL_WAIT.observe(perf_counter() - started)
            yield conn

    @staticmethod
    def _lock_budget(conn: Connection, scope: str) -> dict | None:
        with LOCK_WAIT.time(), tracer().start_as_current_span("ledger.lock_budget"):
            return conn.execute(
                "SELECT * FROM budgets WHERE scope = %s FOR UPDATE", (scope,)
            ).fetchone()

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
        idempotency_key: str | None = None,
    ) -> Attempt:
        if amount_micros <= 0:
            raise ValueError("amount_micros must be positive")

        with self._connection() as conn:
            with conn.transaction():
                budget = self._lock_budget(conn, scope)
                if budget is None:
                    raise LedgerError(f"budget scope not initialized: {scope}")
                if budget["currency"] != currency:
                    raise CurrencyMismatch(
                        f"scope {scope} uses {budget['currency']}, got {currency}"
                    )

                if idempotency_key is not None:
                    previous = idempotency.claim(conn, scope, idempotency_key, request_id)
                    if previous is not None:
                        raise DuplicateRequest(previous)

                existing = conn.execute(
                    "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
                    (request_id, attempt_no),
                ).fetchone()
                if existing is not None:
                    return self._to_attempt(existing)

                available = (
                    budget["limit_micros"] - budget["reserved_micros"] - budget["spent_micros"]
                )
                if amount_micros > available:
                    raise InsufficientBudget(
                        f"scope {scope}: requested {amount_micros}, available {available}"
                    )

                # A lost owner session must not silently accept new work. Shared
                # probes never block each other, including during peer recovery.
                if conn.execute(
                    "SELECT pg_try_advisory_xact_lock_shared(%s) AS lost", (self._owner_id,)
                ).fetchone()["lost"]:
                    raise LedgerError("ledger owner session lost, restart required")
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
                    "usage_source, price_version, created_at, updated_at, owner_id"
                    ") VALUES (%s, %s, %s, %s, %s, %s, %s, NULL, 0, 'RESERVED', "
                    "NULL, %s, %s, %s, %s)",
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
                        self._owner_id,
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
        idempotency_key: str | None = None,
        response_json: dict[str, Any] | None = None,
    ) -> Attempt:
        if actual_micros < 0:
            raise ValueError("actual_micros must be non-negative")
        return self._finish(
            request_id,
            attempt_no,
            AttemptStatus.SETTLED,
            trace,
            idempotency_key,
            response_json,
            actual_micros,
            usage_source,
        )

    def mark_unknown(
        self,
        *,
        request_id: str,
        attempt_no: int,
        trace: dict[str, Any] | None = None,
        idempotency_key: str | None = None,
        response_json: dict[str, Any] | None = None,
    ) -> Attempt:
        return self._finish(
            request_id, attempt_no, AttemptStatus.UNKNOWN, trace, idempotency_key, response_json
        )

    def release(
        self,
        *,
        request_id: str,
        attempt_no: int,
        trace: dict[str, Any] | None = None,
        idempotency_key: str | None = None,
    ) -> Attempt:
        return self._finish(
            request_id, attempt_no, AttemptStatus.RELEASED, trace, idempotency_key, None
        )

    def _finish(
        self,
        request_id: str,
        attempt_no: int,
        target: AttemptStatus,
        trace: dict[str, Any] | None,
        key: str | None,
        snapshot: dict[str, Any] | None,
        actual_micros: int = 0,
        usage_source: str | None = None,
    ) -> Attempt:
        # Lock order is always budget -> attempt -> idempotency key.
        with self._connection() as conn, conn.transaction():
            info = conn.execute(
                "SELECT scope FROM attempts WHERE request_id=%s AND attempt_no=%s",
                (request_id, attempt_no),
            ).fetchone()
            if info is None:
                raise AttemptNotFound(f"attempt {request_id}/{attempt_no}")
            scope = info["scope"]
            self._lock_budget(conn, scope)
            attempt = conn.execute(
                "SELECT * FROM attempts WHERE request_id=%s AND attempt_no=%s FOR UPDATE",
                (request_id, attempt_no),
            ).fetchone()
            current = attempt["status"]
            if current in (AttemptStatus.SETTLED, AttemptStatus.RELEASED):
                if target not in (current, AttemptStatus.UNKNOWN):
                    raise AttemptStateError(f"cannot change {current} to {target}")
                return self._to_attempt(attempt)
            if current == AttemptStatus.UNKNOWN and target == current and snapshot is None:
                # Usage can arrive after loss of the owner session and recovery.
                # Fill a missing trace only once.
                if trace is not None:
                    traces.insert_trace(conn, request_id, trace, replace=False)
                return self._to_attempt(attempt)
            if target == AttemptStatus.SETTLED:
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
            elif target == AttemptStatus.RELEASED:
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
            else:
                conn.execute(
                    "UPDATE attempts SET status='UNKNOWN', updated_at=%s "
                    "WHERE request_id=%s AND attempt_no=%s",
                    (_now(), request_id, attempt_no),
                )

            if trace is not None:
                self._insert_trace(conn, request_id, trace)
            if target == AttemptStatus.RELEASED:
                deleted = idempotency.discard(conn, scope, request_id, key)
                if key is not None and not deleted:
                    raise AttemptStateError("claim no longer owned")
            elif key is not None:
                if snapshot is None:
                    raise AttemptStateError("missing response snapshot")
                self.complete_idempotency(
                    conn,
                    scope=scope,
                    idempotency_key=key,
                    request_id=request_id,
                    response_json=snapshot,
                )
            row = conn.execute(
                "SELECT * FROM attempts WHERE request_id=%s AND attempt_no=%s",
                (request_id, attempt_no),
            ).fetchone()
            return self._to_attempt(row)

    def balance(self, scope: str) -> dict:
        with self.pool.connection() as conn:
            row = conn.execute("SELECT * FROM budgets WHERE scope = %s", (scope,)).fetchone()
            if row is None:
                raise LedgerError(f"budget scope not initialized: {scope}")
            available = row["limit_micros"] - row["reserved_micros"] - row["spent_micros"]
            return {
                "scope": row["scope"],
                "currency": row["currency"],
                "limit": as_float(row["limit_micros"]),
                "reserved": as_float(row["reserved_micros"]),
                "spent": as_float(row["spent_micros"]),
                "available": as_float(available),
            }

    def reserved_total(self, scopes: list[str]) -> int:
        if not scopes:
            return 0
        with self.pool.connection() as conn:
            row = conn.execute(
                "SELECT COALESCE(SUM(reserved_micros), 0)::bigint AS total "
                "FROM budgets WHERE scope = ANY(%s)",
                (scopes,),
            ).fetchone()
            return int(row["total"])

    def collect_totals(self) -> None:
        from app.telemetry import LEDGER_TOTAL, UNKNOWN_AGE, UNKNOWN_COUNT

        with self.pool.connection() as conn:
            row = conn.execute("""
                SELECT coalesce(sum(settled_micros),0) AS settled,
                    coalesce(sum(overage_micros),0) AS overage,
                    coalesce(sum(reserved_micros) FILTER
                      (WHERE status IN ('UNKNOWN','RESERVED')),0) AS outstanding,
                    count(*) FILTER (WHERE status='UNKNOWN') AS unknown_count,
                    coalesce(extract(epoch FROM now()-min(created_at) FILTER
                      (WHERE status='UNKNOWN')),0) AS age FROM attempts
            """).fetchone()
        for kind in ("settled", "overage", "outstanding"):
            LEDGER_TOTAL.labels(kind).set(row[kind])
        UNKNOWN_AGE.set(row["age"])
        UNKNOWN_COUNT.set(row["unknown_count"])

    def recover_orphans(self) -> None:
        """Skip live owner sessions. Pre-upgrade reservations have no owner ID."""
        with self.pool.connection() as conn:
            rows = conn.execute(
                "SELECT request_id, attempt_no, owner_id FROM attempts WHERE status='RESERVED'"
            ).fetchall()
            owners = {row["owner_id"] for row in rows if row["owner_id"] is not None}
            abandoned: set[int | None] = {None}
            for owner in owners:
                if conn.execute(
                    "SELECT pg_try_advisory_xact_lock_shared(%s) AS lost", (owner,)
                ).fetchone()["lost"]:
                    abandoned.add(owner)
        for row in rows:
            if row["owner_id"] in abandoned:
                # Recheck under budget -> attempt locks. A concurrent finish wins.
                self.mark_unknown(request_id=row["request_id"], attempt_no=row["attempt_no"])

    def recover_open_attempts(self) -> list[Attempt]:
        with self.pool.connection() as conn:
            rows = conn.execute(
                "SELECT * FROM attempts WHERE status IN ('RESERVED', 'UNKNOWN') ORDER BY created_at"
            ).fetchall()
            return [self._to_attempt(row) for row in rows]

    def complete_idempotency(
        self,
        conn: Connection,
        *,
        scope: str,
        idempotency_key: str,
        request_id: str,
        response_json: dict[str, Any],
    ) -> None:
        if response_json.get("id") != request_id or not idempotency.complete(
            conn, scope, idempotency_key, request_id, response_json
        ):
            raise AttemptStateError("response does not belong to active claim")

    def restore_response(
        self, *, scope: str, idempotency_key: str, request_id: str, response_json: dict[str, Any]
    ) -> None:
        """Attach a verified, previously lost response to an already settled legacy call."""
        response = ChatResponse.model_validate(response_json)
        if response.metadata.get("request_id") != request_id or not response.choices:
            raise AttemptStateError("invalid replay snapshot")
        with self._connection() as conn, conn.transaction():
            self._lock_budget(conn, scope)
            row = conn.execute(
                "SELECT status FROM attempts WHERE scope=%s AND request_id=%s "
                "AND attempt_no=1 FOR UPDATE",
                (scope, request_id),
            ).fetchone()
            if not row or row["status"] != AttemptStatus.SETTLED:
                raise AttemptStateError("only settled attempts can restore a missing response")
            self.complete_idempotency(
                conn,
                scope=scope,
                idempotency_key=idempotency_key,
                request_id=request_id,
                response_json=response_json,
            )

    def recover_unstarted_claims(self) -> int:
        with self.pool.connection() as conn:
            return idempotency.recover_unstarted(conn)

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
        return traces.get_trace(self.pool, request_id)

    _insert_trace = staticmethod(traces.insert_trace)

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
