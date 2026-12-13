"""Stable evaluation identities, independent of process, output path and labels."""

import hashlib
import json
import re
from uuid import uuid4

from .schema import Conversation


def run_id_or_new(value: str | None) -> str:
    if value is None:
        return uuid4().hex
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}", value):
        raise ValueError("invalid run ID (use 1-128 letters, digits, dots, hyphens or underscores)")
    return value


def digest(*parts: object) -> str:
    return hashlib.sha256(
        json.dumps(parts, sort_keys=True, separators=(",", ":")).encode()
    ).hexdigest()


def validate_samples(samples: list[Conversation]) -> None:
    seen = set()
    for sample in samples:
        ids = [t.turn_id for t in sample.user_turns]
        if not sample.conversation_id.strip() or sample.conversation_id in seen:
            raise ValueError("missing or duplicate conversation ID")
        if not ids or len(set(ids)) != len(ids):
            raise ValueError("missing or duplicate user turn ID")
        seen.add(sample.conversation_id)


def input_hash(sample: Conversation, **config: object) -> str:
    return digest(sample.model_dump(mode="json"), config)
