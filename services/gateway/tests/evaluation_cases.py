from __future__ import annotations

import json
from pathlib import Path

from app.providers import ProviderResult
from eval.schema import Conversation

SEED_DIR = Path("eval/datasets/seed")


def load_seed() -> list[Conversation]:
    conversations = []
    for path in sorted(SEED_DIR.glob("*.jsonl")):
        for line in path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                conversations.append(Conversation.model_validate(json.loads(line)))
    return conversations


class RecordingProvider:
    name = "recording"

    def __init__(self) -> None:
        self.calls: list[list[dict]] = []

    async def chat(self, messages, model, **kwargs):
        self.calls.append([message.model_dump() for message in messages])
        last = messages[-1].content
        return ProviderResult(
            content=f"[recording] {last}",
            model=model,
            prompt_tokens=10,
            completion_tokens=5,
            usage_source="provider",
        )

    def stream(self, messages, model, **kwargs):
        raise NotImplementedError
