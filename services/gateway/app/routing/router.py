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


def fallback_route(task: str, catalog: dict[str, ModelConfig], primary: str | None = None) -> Route:
    tier = primary or TASK_TO_TIER.get(task, Tier.CHEAP)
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


PROFILES = (
    "rule",
    "all_cheap",
    "all_strong",
    "keyword",
    "context",
    "history",
    "multi_signal",
    "no_keyword",
    "no_history",
    "no_context",
)


def select_route(
    task: str, catalog: dict[str, ModelConfig], profile: str, user_turns: list[str]
) -> Route:
    if profile == "rule":
        return route(task, catalog)
    if profile not in PROFILES:
        raise ValueError("unsupported routing profile")
    # User turns only: model-specific answers cannot alter the paired experiment.
    latest = user_turns[-1] if user_turns else ""
    signals = {
        "keyword": any(word in latest for word in ("还是", "投诉", "一直", "没解决")),
        "context": sum(map(len, user_turns)) >= 100,
        "history": len(user_turns) >= 2
        and any(word in user_turns[-2] for word in ("还是", "投诉", "一直", "没解决")),
    }
    if profile.startswith("all_"):
        tier = profile[4:]
    else:
        enabled = {profile} if profile in signals else set(signals) - {profile.removeprefix("no_")}
        tier = (
            Tier.STRONG if any(signals[k] for k in enabled) else TASK_TO_TIER.get(task, Tier.CHEAP)
        )
    flags = ",".join(f"{k}={int(v)}" for k, v in signals.items())
    return Route(tier, catalog[tier].model, f"v1/{profile} task={task} {flags} -> tier={tier}")
