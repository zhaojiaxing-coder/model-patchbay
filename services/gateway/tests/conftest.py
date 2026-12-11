from __future__ import annotations

import os
import uuid

import pytest

from app.ledger import Ledger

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
    return f"test_{uuid.uuid4().hex}"
