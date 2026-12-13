"""Plan one billable attempt without touching the ledger or calling a provider."""

from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING

from app.routing.pricing import Price, estimate_prompt_tokens, max_cost_micros, price_for
from app.routing.router import ModelConfig, Route, fallback_route, force_route, select_route
from app.schemas import ChatMessage

if TYPE_CHECKING:
    from app.providers.base import Provider


@dataclass(frozen=True)
class AttemptPlan:
    route: Route
    provider: Provider
    price: Price
    attempt_no: int
    reservation_micros: int

    def reservation(self, scope: str, request_id: str, currency: str) -> dict[str, str | int]:
        return {
            "scope": scope,
            "request_id": request_id,
            "attempt_no": self.attempt_no,
            "provider": self.route.provider,
            "model": self.route.model,
            "amount_micros": self.reservation_micros,
            "currency": currency,
            "price_version": self.price.version,
        }


@dataclass(frozen=True)
class AttemptPlanner:
    providers: dict[str, Provider]
    catalog: dict[str, ModelConfig]
    task: str
    messages: list[ChatMessage]
    max_output_tokens: int
    profile: str = "rule"

    def primary(self, force_tier: str | None) -> AttemptPlan:
        chosen = (
            force_route(self.task, force_tier, self.catalog)
            if force_tier is not None
            else select_route(
                self.task,
                self.catalog,
                self.profile,
                [m.content for m in self.messages if m.role == "user"],
            )
        )
        return self._plan(chosen, attempt_no=1)

    def fallback(self, primary: AttemptPlan) -> AttemptPlan:
        return self._plan(
            fallback_route(self.task, self.catalog, primary.route.provider), attempt_no=2
        )

    def _plan(self, chosen: Route, attempt_no: int) -> AttemptPlan:
        price = price_for(chosen.provider, chosen.model)
        estimate = estimate_prompt_tokens(self.messages)
        return AttemptPlan(
            route=chosen,
            provider=self.providers[chosen.provider],
            price=price,
            attempt_no=attempt_no,
            reservation_micros=max_cost_micros(price, estimate, self.max_output_tokens),
        )
