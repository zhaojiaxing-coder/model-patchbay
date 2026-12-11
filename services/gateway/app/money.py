from __future__ import annotations

from decimal import Decimal, ROUND_HALF_UP

MICROS = Decimal("1000000")


def to_micros(amount: Decimal | float | str | int) -> int:
    value = Decimal(str(amount)) * MICROS
    return int(value.quantize(Decimal("1"), rounding=ROUND_HALF_UP))


def from_micros(micros: int) -> Decimal:
    return (Decimal(micros) / MICROS).quantize(Decimal("0.000001"))


def as_float(micros: int) -> float:
    return float(from_micros(micros))
