from __future__ import annotations

from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any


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


def from_row(row: dict) -> Attempt:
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
