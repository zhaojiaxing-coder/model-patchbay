from __future__ import annotations

import re
from collections.abc import Iterable

from .schemas import ChatMessage

_MIN_DIGITS = 13
_MAX_DIGITS = 19
# A token is a whole decimal run or a hard boundary. Skip whitespace and dashes.
_TOKEN = re.compile(r"\d+|[^\d\s\u2010-\u2015\u2212\ufe63\uff0d-]+")


def contains_payment_card(messages: Iterable[ChatMessage]) -> bool:
    """Check all contiguous sequences of whole groups, including across roles."""
    candidates: list[str] = []
    for message in messages:
        for match in _TOKEN.finditer(message.content):
            size = match.end() - match.start()
            if size > _MAX_DIGITS or not message.content[match.start()].isdecimal():
                candidates.clear()
                continue

            # Keep each possible group start so a neighbouring number cannot
            # swallow a card. At most 19 starts survive, even for single digits.
            group = match.group()
            candidates = [
                prefix + group for prefix in candidates if len(prefix) + size <= _MAX_DIGITS
            ]
            candidates.append(group)
            for digits in candidates:
                if len(digits) >= _MIN_DIGITS and _passes_luhn(digits):
                    return True
    return False


def _passes_luhn(digits: str) -> bool:
    total = 0
    for index, char in enumerate(reversed(digits)):
        value = int(char)
        if index % 2:
            value *= 2
            if value > 9:
                value -= 9
        total += value
    return total % 10 == 0
