from __future__ import annotations

from dataclasses import dataclass

from app.schemas import ChatMessage


@dataclass(frozen=True)
class Price:
    input_per_1k_micros: int
    output_per_1k_micros: int
    currency: str = "CNY"
    version: str = "v1"


DEFAULT_PRICES: dict[str, Price] = {
    "cheap": Price(input_per_1k_micros=100, output_per_1k_micros=200),
    "strong": Price(input_per_1k_micros=1000, output_per_1k_micros=2000),
}

MODEL_PRICES: dict[str, Price] = {
    "deepseek-chat": Price(input_per_1k_micros=100, output_per_1k_micros=200),
    "gpt-4o-mini": Price(input_per_1k_micros=150, output_per_1k_micros=600),
}


def price_for(tier: str, model: str) -> Price:
    return MODEL_PRICES.get(model, DEFAULT_PRICES.get(tier, DEFAULT_PRICES["cheap"]))


def estimate_prompt_tokens(messages: list[ChatMessage]) -> int:
    # Conservative, provider-independent estimate used for reservation.
    # One token per character overestimates English but avoids under-reserving
    # Chinese/CJK prompts, where a 4-chars-per-token heuristic is too low.
    return max(1, sum(len(m.content) for m in messages) + 4)


def cost_micros(price: Price, prompt_tokens: int, completion_tokens: int) -> int:
    if prompt_tokens + completion_tokens <= 0:
        return 0
    raw = (
        prompt_tokens * price.input_per_1k_micros
        + completion_tokens * price.output_per_1k_micros
    )
    # Providers bill fractional units; the ledger stores integer micro-units.
    return max(1, (raw + 999) // 1000)


def max_cost_micros(
    price: Price,
    prompt_tokens_estimate: int,
    max_output_tokens: int,
) -> int:
    return cost_micros(price, prompt_tokens_estimate, max_output_tokens)
