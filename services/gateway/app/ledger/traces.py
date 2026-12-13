from datetime import UTC, datetime
from typing import Any

from psycopg import Connection
from psycopg_pool import ConnectionPool

from app.ledger.money import as_float


def get_trace(pool: ConnectionPool, request_id: str) -> dict | None:
    with pool.connection() as conn:
        row = conn.execute(
            "SELECT * FROM request_traces WHERE request_id = %s", (request_id,)
        ).fetchone()
        if row is None:
            return None
        return {
            "request_id": row["request_id"],
            "attempts": conn.execute(
                "SELECT attempt_no,provider,model,status,reserved_micros,settled_micros,"
                "overage_micros,usage_source,price_version,created_at,updated_at "
                "FROM attempts WHERE request_id=%s ORDER BY attempt_no", (request_id,)
            ).fetchall(),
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


def insert_trace(
    conn: Connection, request_id: str, trace: dict[str, Any], *, replace: bool = True
) -> None:
    conflict = (
        "DO UPDATE SET provider=EXCLUDED.provider,model=EXCLUDED.model, "
        "route_reason=EXCLUDED.route_reason,status = EXCLUDED.status, "
        "total_cost_micros = EXCLUDED.total_cost_micros, "
        "latency_ms = EXCLUDED.latency_ms"
        if replace
        else "DO NOTHING"
    )
    conn.execute(
        "INSERT INTO request_traces("
        "request_id, session_id, task, route_reason, provider, model, "
        "prompt_version, status, total_cost_micros, currency, latency_ms, created_at"
        ") VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s) "
        "ON CONFLICT (request_id) " + conflict,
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
            datetime.now(UTC),
        ),
    )
