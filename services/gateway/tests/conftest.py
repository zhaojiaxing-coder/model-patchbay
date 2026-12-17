from __future__ import annotations

import os
import uuid

import pytest
from fastapi.testclient import TestClient

from app.ledger import Ledger
from app.main import create_app
from app.providers import FakeProvider

TEST_DATABASE_URL = os.getenv(
    "GATEWAY_TEST_DATABASE_URL",
    "postgresql://zhao@127.0.0.1:55432/model_patchbay",
)


@pytest.fixture
def ledger():
    instance = Ledger(TEST_DATABASE_URL)
    yield instance
    instance.close()


@pytest.fixture
def scope() -> str:
    # A scope also serves as trace session ID. Numeric UUID runs can look like card numbers.
    suffix = uuid.uuid4().hex.translate(str.maketrans("0123456789", "ghijklmnop"))
    return f"test_{suffix}"


@pytest.fixture
def idempotent_chat(ledger, scope):
    ledger.ensure_budget(scope, 1000000, "CNY")
    provider = FakeProvider()
    app = create_app(ledger=ledger, providers={"cheap": provider, "strong": provider})
    body = {
        "messages": [{"role": "user", "content": "hello"}],
        "metadata": {"scope": scope, "session_id": scope, "idempotency_key": "one"},
    }
    yield TestClient(app, raise_server_exceptions=False), provider, body
    with ledger.pool.connection() as conn:
        conn.execute("DELETE FROM request_traces WHERE session_id=%s", (scope,))
        for table in ("idempotency_keys", "attempts", "budgets"):
            conn.execute(f"DELETE FROM {table} WHERE scope=%s", (scope,))
