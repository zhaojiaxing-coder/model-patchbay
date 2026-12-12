from __future__ import annotations

import re
from collections.abc import Iterable

from .schemas import ChatMessage

_MIN_DIGITS = 13
_MAX_DIGITS = 19
# A token is a whole decimal run or a hard boundary. Skip whitespace and dashes.
_TOKEN = re.compile(r"\d+|[^\d\s\u2010-\u2015\u2212\ufe63\uff0d-]+")


def contains_payment_card(messages: Iterable[ChatMessage]) -> bool:
    """Check complete digit runs, including runs split across messages."""
    groups: list[str] = []
    overflow = False

    def flush() -> bool:
        if overflow or not groups:
            return False
        total = sum(len(group) for group in groups)
        if total <= _MAX_DIGITS:
            return total >= _MIN_DIGITS and _passes_luhn("".join(groups))
        # Treat a uniform 4-digit run over 19 digits as one long identifier;
        # do not truncate it into a plausible 16-digit card prefix.
        if all(len(group) == 4 for group in groups):
            return False
        for start in range(len(groups)):
            candidate = ""
            for group in groups[start:]:
                candidate += group
                if len(candidate) > _MAX_DIGITS:
                    break
                if len(candidate) >= _MIN_DIGITS and _passes_luhn(candidate):
                    return True
        return False

    for message in messages:
        # A huge run cannot be a split card. Start a new candidate at the next
        # message, while shorter runs remain carryable across message edges.
        if overflow:
            groups.clear()
            overflow = False
        for match in _TOKEN.finditer(message.content):
            if not message.content[match.start()].isdecimal():
                if flush():
                    return True
                groups.clear()
                overflow = False
                continue

            group = match.group()
            if overflow:
                continue
            if len(group) > _MAX_DIGITS:
                groups.clear()
                overflow = True
                continue
            groups.append(group)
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
