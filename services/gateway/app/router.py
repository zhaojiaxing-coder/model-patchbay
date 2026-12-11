from __future__ import annotations

import os
from dataclasses import dataclass


@dataclass(frozen=True)
class ModelConfig:
    tier: str
    model: str


@dataclass(frozen=True)
class Route:
    provider: str
    model: str
    reason: str


TASK_TO_TIER = {
    "faq_answer": "cheap",
    "ticket_extract": "strong",
    "intent": "cheap",
}


def build_catalog() -> dict[str, ModelConfig]:
    return {
        "cheap": ModelConfig(
            tier="cheap",
            model=os.getenv("GATEWAY_CHEAP_MODEL", "fake-cheap"),
        ),
        "strong": ModelConfig(
            tier="strong",
            model=os.getenv("GATEWAY_STRONG_MODEL", "fake-strong"),
        ),
    }


def route(task: str, catalog: dict[str, ModelConfig]) -> Route:
    tier = TASK_TO_TIER.get(task, "cheap")
    config = catalog[tier]
    return Route(
        provider=tier,
        model=config.model,
        reason=f"task={task} -> tier={tier}",
    )


def fallback_route(task: str, catalog: dict[str, ModelConfig]) -> Route:
    tier = TASK_TO_TIER.get(task, "cheap")
    other = "strong" if tier == "cheap" else "cheap"
    config = catalog[other]
    return Route(
        provider=other,
        model=config.model,
        reason=f"fallback({task}) -> tier={other}",
    )


def force_route(task: str, tier: str, catalog: dict[str, ModelConfig]) -> Route:
    """Eval-only override: force a tier without changing production routing."""
    if tier not in catalog:
        raise ValueError(f"unknown tier: {tier}")
    config = catalog[tier]
    return Route(
        provider=tier,
        model=config.model,
        reason=f"eval_force_tier={tier} task={task}",
    )
