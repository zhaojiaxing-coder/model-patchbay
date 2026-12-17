"""Idempotency SQL. All writes participate in the caller's ledger transaction."""

from typing import Any

from psycopg import Connection
from psycopg.types.json import Jsonb

from app.enums import IdempotencyStatus


def claim(conn: Connection, scope: str, key: str, request_id: str) -> dict[str, Any] | None:
    inserted = conn.execute(
        "INSERT INTO idempotency_keys(scope,idempotency_key,request_id,status,created_at) "
        "VALUES (%s,%s,%s,'in_progress',now()) ON CONFLICT DO NOTHING RETURNING request_id",
        (scope, key, request_id),
    ).fetchone()
    if inserted:
        return None
    existing = conn.execute(
        "SELECT k.*, a.status AS attempt_status FROM idempotency_keys k "
        "LEFT JOIN attempts a ON a.request_id=k.request_id AND a.scope=k.scope AND a.attempt_no=1 "
        "WHERE k.scope=%s AND k.idempotency_key=%s FOR UPDATE OF k",
        (scope, key),
    ).fetchone()
    if existing is None:
        # A concurrent failure released the key. Never send without ownership.
        return {"status": IdempotencyStatus.IN_PROGRESS}
    return existing


def complete(conn: Connection, scope: str, key: str, request_id: str, response: dict) -> bool:
    return (
        conn.execute(
            "UPDATE idempotency_keys SET status='completed', response_json=%s "
            "WHERE scope=%s AND idempotency_key=%s AND request_id=%s AND status='in_progress'",
            (Jsonb(response), scope, key, request_id),
        ).rowcount
        == 1
    )


def discard(conn: Connection, scope: str, request_id: str, key: str | None) -> int:
    return conn.execute(
        "DELETE FROM idempotency_keys WHERE scope=%s AND request_id=%s AND status='in_progress' "
        "AND (%s::text IS NULL OR idempotency_key=%s)",
        (scope, request_id, key, key),
    ).rowcount


def recover_unstarted(conn: Connection) -> int:
    # Old versions committed the key before reserve and released before deleting it.
    return conn.execute(
        "DELETE FROM idempotency_keys k WHERE k.status='in_progress' AND NOT EXISTS "
        "(SELECT 1 FROM attempts a WHERE a.request_id=k.request_id AND a.scope=k.scope "
        "AND a.status <> 'RELEASED')"
    ).rowcount
