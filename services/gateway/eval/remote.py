"""HTTP boundary for a dedicated Go evaluation instance."""

from __future__ import annotations

import os
from typing import Any

import httpx


def endpoint() -> str:
    return os.environ.get("EVAL_GATEWAY_URL", "http://127.0.0.1:18001")


def headers() -> dict[str, str]:
    token = os.environ.get("GATEWAY_EVAL_TOKEN", "")
    if not token.strip():
        raise ValueError("set GATEWAY_EVAL_TOKEN for the isolated Go evaluation gateway")
    return {"X-Eval-Token": token}


def runtime() -> dict[str, Any]:
    with httpx.Client(base_url=endpoint(), headers=headers(), trust_env=False) as client:
        response = client.get("/internal/eval/runtime")
        response.raise_for_status()
        data = response.json()
    if data.get("implementation") != "go" or not data.get("revision"):
        raise ValueError("expected a versioned Go evaluation gateway")
    return data


def provider_mode(config: dict) -> str:
    models = config["models"]
    if set(models) != {"cheap", "strong"}:
        raise ValueError("incomplete provider inventory")
    return "fake" if all(m["provider"] == "FakeProvider" for m in models.values()) else "real"


def client(config: dict, trace_headers: dict | None = None) -> httpx.AsyncClient:
    return httpx.AsyncClient(
        base_url=endpoint(),
        headers={**(trace_headers or {}), **headers(), "X-Eval-Revision": config["revision"]},
        timeout=90,
        trust_env=False,
    )


async def totals(config: dict, scopes: list[str]) -> dict:
    async with client(config) as session:
        response = await session.post("/internal/eval/totals", json=scopes)
        response.raise_for_status()
        return response.json()
