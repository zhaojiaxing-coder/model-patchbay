from __future__ import annotations

import os
from dataclasses import dataclass
from decimal import Decimal


@dataclass(frozen=True)
class Settings:
    database_url: str = os.getenv(
        "GATEWAY_DATABASE_URL",
        "postgresql://zhao@127.0.0.1:55432/model_patchbay",
    )
    default_scope: str = os.getenv("GATEWAY_DEFAULT_SCOPE", "default")
    default_budget: Decimal = Decimal(os.getenv("GATEWAY_DEFAULT_BUDGET", "1.00"))
    business_scope: str = os.getenv("GATEWAY_BUSINESS_SCOPE", "business")
    business_budget: Decimal = Decimal(os.getenv("GATEWAY_BUSINESS_BUDGET", "5.00"))
    currency: str = os.getenv("GATEWAY_CURRENCY", "CNY")
    default_prompt_version: str = os.getenv("GATEWAY_PROMPT_VERSION", "v1")


settings = Settings()
