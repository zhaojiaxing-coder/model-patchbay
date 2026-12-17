# Model Patchbay Gateway

M1: unified non-streaming chat API, two provider adapters (or fake providers),
PostgreSQL budget ledger, Trace, static task routing.

M2: SSE streaming, first-content commit point, one pre-content fallback,
mid-stream incomplete, client cancellation, usage/unknown handling.

## Online gateway

Run **make gateway-run** from the repository root. See [Docker, evaluation and rollback](../../docs/go-gateway.md) for required environment variables.
The Go module starts in [online/main.go](online/main.go). Run `make gateway-go-unit`
at the repository root to try the [routing and pricing](online/internal/routing/)
and [provider streaming](online/internal/provider/) tests in Docker without a database.
[chat.go](online/chat.go) coordinates reservation, outbound admission, stream commitment
and finalization. [The ledger](online/internal/ledger) uses the existing PostgreSQL
schema. The Python service below is retained for parity testing and rollback.

## Python reference lifecycle

[Backend architecture and source map](../../docs/01-architecture.md)

1. `app/main.py` wires the HTTP endpoints. `app/admission/checks.py` validates options,
   checks scope and rejects payment cards before idempotency, billing or SSE.
2. `app/routing/attempts.py` chooses the route and calculates a reservation for each
   attempt. The caller must reserve before invoking a provider.
3. `app/execution/completion.py` manages non-streaming replay, calls and settlement.
   `app/execution/streaming/engine.py` owns the stream commit point, fallback and cancellation.
4. `app/ledger/store.py` owns PostgreSQL transactions. Unknown usage stays reserved.
   The [offline evaluation harness](eval/README.md) runs separately.

## Recovery

The non-streaming path commits the key and reservation together before calling
the provider. A second transaction commits the attempt, balance, Trace and
replay snapshot together. An explicit provider failure releases the reservation
and removes only that request's active claim. Missing usage keeps the reservation
even when the reply is replayable.

Startup clears legacy claims without a chargeable attempt and moves reservations
to UNKNOWN only after their owning PostgreSQL session lock is gone. A live peer's
reservation stays RESERVED. If an instance loses its owner connection, it refuses
new reservations until restart. A key with a possible charge and no snapshot
returns HTTP 409 with `reconciliation_required` and the original `X-Request-ID`.
Use the ID to inspect attempt 1. Its Trace may be absent.

- First verify the original worker has stopped and obtain provider billing evidence.
  Startup can observe reservations belonging to another live instance.
- For a confirmed unbilled UNKNOWN attempt, `Ledger.release` releases funds
  and removes the matching in-progress claim. A completed key remains replayable.
- For a billed UNKNOWN attempt, use `Ledger.settle` with verified usage. Supply
  the key, original response and Trace together when available. For a legacy
  SETTLED attempt missing only its replay snapshot, `Ledger.restore_response`
  checks scope, key, request ID, response shape and attempt state.
- Without evidence leave the claim blocked. These are internal Python methods.
  There is no public reconciliation endpoint or automatic provider bill import.

## Requirements

- Python 3.12+
- PostgreSQL 16 (local script: `scripts/dev-postgres.sh`)

## Setup

```bash
# from repo root
./scripts/dev-postgres.sh start

cd services/gateway
python3 -m venv .venv
.venv/bin/pip install -e ".[dev,worker]"
# Use an existing dedicated PostgreSQL test database.
GATEWAY_TEST_DATABASE_URL=postgresql://$USER@127.0.0.1:55432/model_patchbay_gateway_test \
  .venv/bin/pytest -q
.venv/bin/ruff check app tests
```

## Run the reference only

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
