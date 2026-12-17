from __future__ import annotations

from typing import Any

from psycopg import Connection

from app.enums import AttemptStatus
from app.schemas import ChatResponse

from . import idempotency, queries, traces, writes
from .attempts import (
    Attempt,
    AttemptNotFound,
    AttemptStateError,
    CurrencyMismatch,
    DuplicateRequest,
    InsufficientBudget,
    LedgerError,
    from_row,
)
from .session import LedgerSession

# Preserve both public import paths for ledger exceptions.
__all__ = [
    "Attempt",
    "AttemptNotFound",
    "AttemptStateError",
    "CurrencyMismatch",
    "DuplicateRequest",
    "InsufficientBudget",
    "Ledger",
    "LedgerError",
]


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
        self._session = LedgerSession(
            database_url, pool_min_size=pool_min_size, pool_max_size=pool_max_size
        )
        self.pool = self._session.pool

    def close(self) -> None:
        self._session.close()

    def ensure_budget(
        self, scope: str, limit_micros: int, currency: str, *, eval_input_hash: str | None = None
    ) -> None:
        self._session.ensure_budget(scope, limit_micros, currency, eval_input_hash=eval_input_hash)

    def scope_exists(self, scope: str) -> bool:
        return self._session.scope_exists(scope)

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
        with self._session.connection() as conn, conn.transaction():
            budget = self._session.lock_budget(conn, scope)
            return writes.reserve(
                conn,
                budget,
                self._session.owner_id,
                scope=scope,
                request_id=request_id,
                attempt_no=attempt_no,
                provider=provider,
                model=model,
                amount_micros=amount_micros,
                currency=currency,
                price_version=price_version,
                idempotency_key=idempotency_key,
            )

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
        with self._session.connection() as conn, conn.transaction():
            attempt = self._session.lock_attempt(conn, request_id, attempt_no)
            scope = attempt["scope"]
            replay = writes.transition(
                conn, attempt, target, trace, snapshot, actual_micros, usage_source
            )
            if replay is not None:
                return replay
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
            return from_row(row)

    def balance(self, scope: str) -> dict:
        return queries.balance(self.pool, scope)

    def reserved_total(self, scopes: list[str]) -> int:
        return queries.reserved_total(self.pool, scopes)

    def collect_totals(self) -> None:
        queries.collect_totals(self.pool)

    def recover_orphans(self) -> None:
        for request_id, attempt_no in self._session.abandoned_attempts():
            # Recheck under budget -> attempt locks. A concurrent finish wins.
            self.mark_unknown(request_id=request_id, attempt_no=attempt_no)

    def recover_open_attempts(self) -> list[Attempt]:
        return queries.recover_open_attempts(self.pool)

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
        with self._session.connection() as conn, conn.transaction():
            self._session.lock_budget(conn, scope)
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
