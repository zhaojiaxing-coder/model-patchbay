from __future__ import annotations

import re
from collections.abc import Iterable

from app.schemas import ChatMessage

_MIN_DIGITS = 13
_MAX_DIGITS = 19
# A token is a whole decimal run or a hard boundary. Skip whitespace and dashes.
_TOKEN = re.compile(r"\d+|[^\d\s\u2010-\u2015\u2212\ufe63\uff0d-]+")


def contains_payment_card(messages: Iterable[ChatMessage]) -> bool:
    """Check complete digit runs, including runs split across messages."""
    groups: list[str] = []

    def flush() -> bool:
        # Never truncate a long identifier written in uniform four-digit groups.
        if len(groups) >= 5 and all(len(group) == 4 for group in groups):
            return False
        for start in range(len(groups)):
            candidate = ""
            for end in range(start, len(groups)):
                candidate += groups[end]
                if len(candidate) > _MAX_DIGITS:
                    break
                if len(candidate) >= _MIN_DIGITS and _passes_luhn(candidate):
                    return True
        return False

    for message in messages:
        for match in _TOKEN.finditer(message.content):
            # An oversized decimal run separates candidates on either side.
            if match.end() - match.start() <= _MAX_DIGITS and match.group()[0].isdecimal():
                groups.append(match.group())
            else:
                if flush():
                    return True
                groups.clear()
    return flush()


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
