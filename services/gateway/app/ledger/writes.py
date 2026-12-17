from __future__ import annotations

from typing import Any

from psycopg import Connection

from app.enums import AttemptStatus

from . import idempotency, traces
from .attempts import (
    Attempt,
    AttemptStateError,
    CurrencyMismatch,
    DuplicateRequest,
    InsufficientBudget,
    LedgerError,
    _now,
    from_row,
)


def reserve(
    conn: Connection,
    budget: dict | None,
    owner_id: int,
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
    if budget is None:
        raise LedgerError(f"budget scope not initialized: {scope}")
    if budget["currency"] != currency:
        raise CurrencyMismatch(f"scope {scope} uses {budget['currency']}, got {currency}")

    if idempotency_key is not None:
        previous = idempotency.claim(conn, scope, idempotency_key, request_id)
        if previous is not None:
            raise DuplicateRequest(previous)

    existing = conn.execute(
        "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
        (request_id, attempt_no),
    ).fetchone()
    if existing is not None:
        return from_row(existing)

    available = budget["limit_micros"] - budget["reserved_micros"] - budget["spent_micros"]
    if amount_micros > available:
        raise InsufficientBudget(f"scope {scope}: requested {amount_micros}, available {available}")

    # A lost owner session must not silently accept new work. Shared
    # probes never block each other, including during peer recovery.
    if conn.execute("SELECT pg_try_advisory_xact_lock_shared(%s) AS lost", (owner_id,)).fetchone()[
        "lost"
    ]:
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
            owner_id,
        ),
    )
    row = conn.execute(
        "SELECT * FROM attempts WHERE request_id = %s AND attempt_no = %s",
        (request_id, attempt_no),
    ).fetchone()
    return from_row(row)


def transition(
    conn: Connection,
    attempt: dict,
    target: AttemptStatus,
    trace: dict[str, Any] | None,
    snapshot: dict[str, Any] | None,
    actual_micros: int,
    usage_source: str | None,
) -> Attempt | None:
    """Return an already final attempt on replay, otherwise apply the locked transition."""
    request_id = attempt["request_id"]
    attempt_no = attempt["attempt_no"]
    current = attempt["status"]
    if current in (AttemptStatus.SETTLED, AttemptStatus.RELEASED):
        if target not in (current, AttemptStatus.UNKNOWN):
            raise AttemptStateError(f"cannot change {current} to {target}")
        return from_row(attempt)
    if current == AttemptStatus.UNKNOWN and target == current and snapshot is None:
        # Usage can arrive after loss of the owner session and recovery.
        # Fill a missing trace only once.
        if trace is not None:
            traces.insert_trace(conn, request_id, trace, replace=False)
        return from_row(attempt)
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

    return None
