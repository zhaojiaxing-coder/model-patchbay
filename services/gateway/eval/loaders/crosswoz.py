from __future__ import annotations

import hashlib
import json
from collections.abc import Iterable
from pathlib import Path

from ..schema import Action, Conversation, Role, TicketFields, Turn

SOURCE_URL = "https://github.com/thu-coai/CrossWOZ"
SOURCE_VERSION = "data/crosswoz/test.json"
LICENSE = "CC-BY-4.0"


def _domain(goal: list) -> str:
    if not goal:
        return "unknown"
    first = goal[0]
    return str(first[1]) if len(first) > 1 else "unknown"


def _split(domain: str) -> str:
    # Group split: every conversation in the same domain goes to the same side.
    digest = hashlib.sha1(domain.encode("utf-8")).digest()
    return "holdout" if digest[0] % 10 < 3 else "dev"


def _asks_for_info(message: dict | None) -> bool:
    if message is None:
        return False
    for act in message.get("dialog_act") or []:
        if isinstance(act, list) and len(act) > 1 and act[1] in {"Request", "Ask"}:
            return True
    return False


def _turn_from_message(message: dict, turn_id: int, next_message: dict | None) -> Turn:
    role = Role.USER if message.get("role") == "usr" else Role.ASSISTANT
    expected: Action | None = None
    answer_points: list[str] = []
    if role == Role.USER and next_message is not None:
        next_text = str(next_message.get("content", ""))
        answer_points = [next_text] if next_text else []
        # Use CrossWOZ's own dialog acts, not the policy's keyword heuristics.
        expected = Action.CLARIFY if _asks_for_info(next_message) else Action.AI_RESOLVED
    return Turn(
        turn_id=turn_id,
        role=role,
        text=str(message.get("content", "")),
        expected_action=expected,
        answer_points=answer_points,
    )


def convert(conversation_id: str, payload: dict) -> Conversation:
    messages = payload.get("messages") or []
    turns: list[Turn] = []
    for index, message in enumerate(messages):
        next_message = messages[index + 1] if index + 1 < len(messages) else None
        turns.append(_turn_from_message(message, index, next_message))

    user_expected = [
        turn.expected_action for turn in turns if turn.role == Role.USER
    ]
    final_label = (
        Action.CLARIFY
        if user_expected and user_expected[-1] == Action.CLARIFY
        else Action.AI_RESOLVED
    )
    domain = _domain(payload.get("goal") or [])

    return Conversation(
        conversation_id=f"crosswoz-{conversation_id}",
        turns=turns,
        final_label=final_label,
        ticket_fields=TicketFields(),
        source="CrossWOZ",
        source_url=SOURCE_URL,
        source_version=SOURCE_VERSION,
        license=LICENSE,
        language="zh",
        scenario="booking_info",
        difficulty="multi_turn",
        template_family=f"crosswoz:{domain}",
        source_type="crowd_task",
        label_source="dialog_act",
        pii_status="checked",
        split=_split(domain),
    )


def load_crosswoz(
    path: str | Path,
    ids: Iterable[str] | None = None,
) -> list[Conversation]:
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError("CrossWOZ test.json must be a dict keyed by conversation id")
    selected = list(data) if ids is None else [str(item) for item in ids]
    conversations = []
    for conversation_id in selected:
        if conversation_id not in data:
            raise KeyError(f"conversation not found: {conversation_id}")
        conversations.append(convert(conversation_id, data[conversation_id]))
    return conversations
