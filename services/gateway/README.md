# Model Patchbay Gateway (M1 + M2)

M1: unified non-streaming chat API, two provider adapters (or fake providers),
PostgreSQL budget ledger, Trace, static task routing.

M2: SSE streaming, first-content commit point, one pre-content fallback,
mid-stream incomplete, client cancellation, usage/unknown handling.

Not in M1/M2: Prompt gate, eval harness, business service, shared provider pool/backpressure.

## Requirements

- Python 3.12+
- PostgreSQL 16 (local script: `scripts/dev-postgres.sh`)

## Setup

```bash
# from repo root
./scripts/dev-postgres.sh start

cd services/gateway
python3 -m venv .venv
.venv/bin/pip install -e ".[dev]"
.venv/bin/pytest
```

## Run

```bash
cd services/gateway
GATEWAY_DATABASE_URL=postgresql://$USER@127.0.0.1:55432/model_patchbay \
.venv/bin/uvicorn app.main:create_app --factory --reload --port 8000
```

Startup ensures two budget scopes: `default` and `business`. Override with
`GATEWAY_BUSINESS_SCOPE` / `GATEWAY_BUSINESS_BUDGET` (default `business` / `5.00`).

Streaming requests do not support `idempotency_key`; use non-streaming calls
for gateway-level idempotency, or rely on the Java business turn table.

## API

- `GET /health`
- `GET /v1/balance?scope=default`
- `GET /v1/traces/{request_id}`
- `POST /v1/chat/completions` (supports `stream=true`; SSE events `delta / error / done`)

Example:

```bash
curl -s http://127.0.0.1:8000/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{
    "messages": [{"role": "user", "content": "退款多久到账？"}],
    "stream": false,
    "metadata": {"task": "faq_answer", "scope": "default"}
  }'
```

## Providers

Without provider env vars, the gateway uses deterministic `FakeProvider`s.
To use real OpenAI-compatible providers, set:

```bash
export GATEWAY_CHEAP_BASE_URL=https://api.deepseek.com/v1
export GATEWAY_CHEAP_API_KEY=...
export GATEWAY_CHEAP_MODEL=deepseek-chat

export GATEWAY_STRONG_BASE_URL=...
export GATEWAY_STRONG_API_KEY=...
export GATEWAY_STRONG_MODEL=...
```

See `.env.example`.

## Ledger invariants

- Every outbound attempt reserves an upper-bound cost first.
- Settlement/release happens in one transaction with the attempt state.
- `attempt_id` is `(request_id, attempt_no)`; duplicate imports only settle once.
- Unknown usage stays reserved until reconciled.
- All writes lock the budget row first, then the attempt row.

## Mirror setup

`scripts/mirrors.sh` configures Homebrew / pip / npm mirrors and a
`brew_install` fallback helper.
