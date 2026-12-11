from __future__ import annotations

import concurrent.futures
import os

import pytest

from app.ledger import InsufficientBudget, Ledger
from app.money import to_micros

TEST_DATABASE_URL = os.getenv(
    "GATEWAY_TEST_DATABASE_URL",
    "postgresql://zhao@127.0.0.1:55432/model_patchbay",
)


def reserve(ledger: Ledger, scope: str, request_id: str, amount: str = "0.10"):
    return ledger.reserve(
        scope=scope,
        request_id=f"{scope}:{request_id}",
        attempt_no=1,
        provider="cheap",
        model="fake-cheap",
        amount_micros=to_micros(amount),
        currency="CNY",
    )


def test_reserve_and_settle_updates_balance(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    attempt = reserve(ledger, scope, "req_1")
    assert ledger.balance(scope)["reserved"] == pytest.approx(0.10)

    ledger.settle(
        request_id=attempt.request_id,
        attempt_no=1,
        actual_micros=to_micros("0.03"),
        usage_source="provider",
    )
    balance = ledger.balance(scope)
    assert balance["reserved"] == pytest.approx(0.0)
    assert balance["spent"] == pytest.approx(0.03)
    assert balance["available"] == pytest.approx(0.97)


def test_insufficient_budget_is_rejected(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    reserve(ledger, scope, "req_1", "1.00")
    with pytest.raises(InsufficientBudget):
        reserve(ledger, scope, "req_2", "0.01")


def test_reserve_is_idempotent(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    first = reserve(ledger, scope, "req_1")
    second = reserve(ledger, scope, "req_1")
    assert first == second
    assert ledger.balance(scope)["reserved"] == pytest.approx(0.10)


def test_concurrent_reserve_only_one_wins(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")

    def try_reserve(request_id: str) -> str:
        try:
            reserve(ledger, scope, request_id, "0.60")
            return "ok"
        except InsufficientBudget:
            return "rejected"

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(try_reserve, ["req_a", "req_b"]))

    assert sorted(results) == ["ok", "rejected"]
    assert ledger.balance(scope)["reserved"] == pytest.approx(0.60)


def test_unknown_usage_stays_reserved_until_settled(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    attempt = reserve(ledger, scope, "req_1")
    ledger.mark_unknown(request_id=attempt.request_id, attempt_no=1)
    assert ledger.balance(scope)["reserved"] == pytest.approx(0.10)

    ledger.settle(
        request_id=attempt.request_id,
        attempt_no=1,
        actual_micros=to_micros("0.04"),
        usage_source="reconciled",
    )
    balance = ledger.balance(scope)
    assert balance["reserved"] == pytest.approx(0.0)
    assert balance["spent"] == pytest.approx(0.04)


def test_release_returns_reserved_budget(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    attempt = reserve(ledger, scope, "req_1")
    ledger.release(request_id=attempt.request_id, attempt_no=1)
    assert ledger.balance(scope)["reserved"] == pytest.approx(0.0)


def test_recovery_sees_open_attempt_and_can_settle(ledger, scope):
    ledger.ensure_budget(scope, to_micros("1.00"), "CNY")
    attempt = reserve(ledger, scope, "req_1")

    recovered = Ledger(TEST_DATABASE_URL)
    try:
        open_attempts = [
            item for item in recovered.recover_open_attempts()
            if item.scope == scope
        ]
        assert len(open_attempts) == 1
        assert open_attempts[0].request_id == attempt.request_id

        recovered.settle(
            request_id=attempt.request_id,
            attempt_no=1,
            actual_micros=to_micros("0.02"),
            usage_source="reconciled",
        )
        assert recovered.balance(scope)["spent"] == pytest.approx(0.02)
    finally:
        recovered.close()
