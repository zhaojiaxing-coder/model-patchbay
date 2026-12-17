from __future__ import annotations

from psycopg_pool import ConnectionPool

from app.ledger.money import as_float

from .attempts import Attempt, LedgerError, from_row


def balance(pool: ConnectionPool, scope: str) -> dict:
    with pool.connection() as conn:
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


def reserved_total(pool: ConnectionPool, scopes: list[str]) -> int:
    if not scopes:
        return 0
    with pool.connection() as conn:
        row = conn.execute(
            "SELECT COALESCE(SUM(reserved_micros), 0)::bigint AS total "
            "FROM budgets WHERE scope = ANY(%s)",
            (scopes,),
        ).fetchone()
        return int(row["total"])


def collect_totals(pool: ConnectionPool) -> None:
    from app.telemetry import LEDGER_TOTAL, UNKNOWN_AGE, UNKNOWN_COUNT

    with pool.connection() as conn:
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


def recover_open_attempts(pool: ConnectionPool) -> list[Attempt]:
    with pool.connection() as conn:
        rows = conn.execute(
            "SELECT * FROM attempts WHERE status IN ('RESERVED', 'UNKNOWN') ORDER BY created_at"
        ).fetchall()
        return [from_row(row) for row in rows]
