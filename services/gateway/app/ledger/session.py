from __future__ import annotations

from collections.abc import Iterator
from contextlib import ExitStack, contextmanager
from secrets import randbits
from time import perf_counter

from psycopg import Connection
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

from app.ledger.schema import SCHEMA
from app.telemetry import LOCK_WAIT, POOL_WAIT, tracer

from .attempts import AttemptNotFound, LedgerError, _now

SCHEMA_LOCK_ID = -781041122


class LedgerSession:
    """Own the pool and a separate PostgreSQL session for cross-instance recovery."""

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
        self.owner_id = randbits(63)
        with ExitStack() as cleanup:
            cleanup.callback(self.pool.close)
            self._init_schema()
            self.owner = Connection.connect(database_url, autocommit=True)
            cleanup.callback(self.owner.close)
            if not self.owner.execute(
                "SELECT pg_try_advisory_lock(%s)", (self.owner_id,)
            ).fetchone()[0]:
                raise LedgerError("ledger owner lock unavailable")
            cleanup.pop_all()

    def close(self) -> None:
        self.pool.close()
        self.owner.close()

    def _init_schema(self) -> None:
        with self.pool.connection() as conn:
            with conn.transaction():
                # Serialize concurrent cold starts, including additive schema upgrades.
                conn.execute("SELECT pg_advisory_xact_lock(%s)", (SCHEMA_LOCK_ID,))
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
    def connection(self) -> Iterator[Connection]:
        started = perf_counter()
        with self.pool.connection() as conn:
            POOL_WAIT.observe(perf_counter() - started)
            yield conn

    @staticmethod
    def lock_budget(conn: Connection, scope: str) -> dict | None:
        with LOCK_WAIT.time(), tracer().start_as_current_span("ledger.lock_budget"):
            return conn.execute(
                "SELECT * FROM budgets WHERE scope = %s FOR UPDATE", (scope,)
            ).fetchone()

    def lock_attempt(self, conn: Connection, request_id: str, attempt_no: int) -> dict:
        """Read the immutable scope first, then lock budget before attempt."""
        info = conn.execute(
            "SELECT scope FROM attempts WHERE request_id=%s AND attempt_no=%s",
            (request_id, attempt_no),
        ).fetchone()
        if info is None:
            raise AttemptNotFound(f"attempt {request_id}/{attempt_no}")
        scope = info["scope"]
        self.lock_budget(conn, scope)
        attempt = conn.execute(
            "SELECT * FROM attempts WHERE request_id=%s AND attempt_no=%s FOR UPDATE",
            (request_id, attempt_no),
        ).fetchone()
        return attempt

    def abandoned_attempts(self) -> Iterator[tuple[str, int]]:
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
                yield row["request_id"], row["attempt_no"]
