from __future__ import annotations

import os
from dataclasses import dataclass

from app.enums import Task, Tier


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
    Task.FAQ_ANSWER: Tier.CHEAP,
    Task.TICKET_EXTRACT: Tier.STRONG,
    Task.INTENT: Tier.CHEAP,
}


def build_catalog() -> dict[str, ModelConfig]:
    return {
        Tier.CHEAP: ModelConfig(
            tier=Tier.CHEAP,
            model=os.getenv("GATEWAY_CHEAP_MODEL", "fake-cheap"),
        ),
        Tier.STRONG: ModelConfig(
            tier=Tier.STRONG,
            model=os.getenv("GATEWAY_STRONG_MODEL", "fake-strong"),
        ),
    }


def route(task: str, catalog: dict[str, ModelConfig]) -> Route:
    tier = TASK_TO_TIER.get(task, Tier.CHEAP)
    config = catalog[tier]
    return Route(
        provider=tier,
        model=config.model,
        reason=f"task={task} -> tier={tier}",
    )


def fallback_route(task: str, catalog: dict[str, ModelConfig]) -> Route:
    tier = TASK_TO_TIER.get(task, Tier.CHEAP)
    other = Tier.STRONG if tier == Tier.CHEAP else Tier.CHEAP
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
