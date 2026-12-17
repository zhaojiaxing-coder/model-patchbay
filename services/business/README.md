# Model Patchbay Business Service

Java Spring Boot business service: sessions, intent, FAQ, ticket state machine,
evidence-based clarification and handoff. It calls the Python gateway over HTTP; it never
calls an LLM provider directly.

## Package layout

See [module boundaries](../../docs/15-code-structure.md). Start with `conversation.application.MessageWorkflow` for message decisions and `TurnTransactionService` for transactions. `ArchitectureTest` requires a full JDK with jdeps.

The manual handoff response replays the ticket total at completion. Ordinary message responses keep the per-turn count. Both message transports use the same operation identity. Legacy hashes are checked against the original user message.

## Boundary

- **Java owns**: session/message, intent, FAQ retrieval, ticket state machine,
  evidence-based clarification and handoff.
- **Python owns**: model routing, streaming/failover, cost ledger, Trace,
  evaluation, prompt versions.
- **Never**: call a Provider from Java; use LangChain4j `ChatLanguageModel` /
  `ChatMemory` / tool orchestration.

Only the FAQ module uses LangChain4j, for the local BGE Chinese embedding model. See [the retrieval drill](../../docs/evidence/README.md).

## Stack

- Java 21
- Spring Boot 4.2.0
- MyBatis-Plus 3.5.19
- **PostgreSQL 16** for business tables
- Flyway 12 for versioned migrations
- springdoc-openapi 3.2.1
- Actuator + Micrometer Prometheus

The Python gateway ledger lives in PostgreSQL database `model_patchbay`; the
business service uses the same PostgreSQL instance but a separate database
`model_patchbay_business`. One database engine, two bounded contexts.

## Local setup

```bash
/opt/homebrew/opt/postgresql@16/bin/createdb \
  -h 127.0.0.1 -p 55432 -U zhao model_patchbay_business

cd services/business
mvn -q test
mvn spring-boot:run
```

Flyway applies migrations through the latest versioned migration on startup.
The nullable `turns.failure_code` records payment-card rejections. Existing
failures retain their original retry restrictions.

Environment variables:

```bash
export DB_URL='jdbc:postgresql://127.0.0.1:55432/model_patchbay_business'
export DB_USERNAME=zhao
export DB_PASSWORD=
export GATEWAY_BASE_URL=http://127.0.0.1:8000
```

Timestamps are written as UTC with `Time.now()` and stored in `TIMESTAMP`
columns. Keep the API and database in UTC; convert at the presentation boundary.

## Endpoints

- `POST /api/evaluations` — submit a `gateway_compare` or `business_replay` job with an idempotency key; returns `202`, `jobId`, `runId` and the report URL
- `GET /api/evaluations/{jobId}` — query job status, progress and retry/error fields
- `GET /api/evaluations/{jobId}/report` — read the structured report after it is stored
- `POST /api/evaluations/{jobId}/cancel` — cancel queued work or request cancellation of running work
- `POST /api/sessions` — create session, optionally pass `idempotencyKey` and `inputHash` SHA-256 hex digests to replay the same session creation
- `POST /api/sessions/{id}/messages` — send a turn (`turnId`, `content`, optional `idempotencyKey`)
- `POST /api/sessions/{id}/messages/stream` — same request, SSE `delta / done / error`
- `GET /api/sessions/{id}` — session, messages, ticket summary, handoff state
- `GET /api/sessions/{id}/turns/{turnId}` — recover the committed response or failure code
- `GET /api/traces/{requestId}` — proxy the gateway Trace
- `POST /api/tickets/{id}/confirm` — confirm a DRAFT ticket
- `POST /api/tickets/{id}/cancel` — cancel a DRAFT ticket
- `GET /api/tickets/{id}` — ticket detail
- `POST /api/sessions/{id}/handoff` — request human handoff
- `GET /api/health`, `GET /actuator/health`, `GET /actuator/prometheus`
- `GET /swagger-ui.html`, `GET /v3/api-docs`

## Data model

- `sessions` — status, current turn, risk streak, optimistic `version`
- `turns` — `(session_id, turn_id)` primary key, idempotency key, request hash,
  `PROCESSING / COMPLETED / FAILED`, stored response for replay
- `messages` — unique `(session_id, turn_id, role)`, FK to `turns`
- `tickets` — DRAFT / CONFIRMED / CANCELLED, operation + idempotency key,
  request hash, order/issue columns, JSON fields
- `ticket_events` — append-only, from/to status, source turn, actor
- `handoffs` / `handoff_events` — one active handoff per session, append-only events
- `evaluation_jobs` / `evaluation_reports` — frozen evaluation input, task state and structured report
- `outbox_events` — transactional events awaiting the RabbitMQ relay

## Flow

[Backend architecture and source map](../../docs/01-architecture.md)

Both message endpoints use `MessageWorkflow` for claims, local actions and FAQ
evidence. Only a GatewayAnswer plan reaches `GatewayRequestFactory`. An empty FAQ result
prompts for details locally. A consecutive miss after that clarification
requests a human. `TurnTransactionService.complete` returns the same response it stores
in `turns.response_json`, so switching transports on replay preserves the
original ticket, decision reason and evidence.

1. `POST /api/sessions/{id}/messages` claims a turn with a session row lock and
   `turns` unique key. Duplicate turns replay the stored response; concurrent
   in-progress turns get `409 TURN_IN_PROGRESS`.
2. The business rule chooses ANSWER / CLARIFY / DRAFT_TICKET / HANDOFF / REFUSE.
3. FAQ answers call the Python gateway; ticket and handoff paths are decided by
   Java rules and persisted transactionally.
4. Ticket creation writes the draft + CREATED event; confirm/cancel uses a
   conditional `WHERE status='DRAFT'` update, so only one transition wins.
5. Gateway HTTP calls happen outside the database transaction; failures mark the
   turn FAILED so a retry can proceed.

## Streaming (M5)

`POST /api/sessions/{id}/messages/stream` claims the turn, proxies gateway SSE
deltas, and persists the assistant message only after `done`. Cancellation
closes the in-flight `sendAsync`, the arrived response body, and the SSE
emitter; complete/cancel share one terminal CAS. The frontend lives in
`frontend/`; see `docs/10-m5-frontend.md`.

The streaming gateway request does **not** send `idempotency_key` (M2 rejects
that combination). Turn idempotency stays in `turns`.

## Tests

For both backends, run `make backend-test` from the repository root with the
[isolated database and Redis settings](../../docs/15-code-structure.md). The Java
suite uses two class workers. HTTP scenarios share one locked gateway fixture.
Set `KB_TEST_URL` to a separate PostgreSQL database with pgvector for knowledge publication.


```bash
mvn -q test
```

To include the conversation, evaluation and ticket integration tests, point BUSINESS_TEST_DB_URL at a dedicated
PostgreSQL database. Flyway migrates it on startup. The test starts a local
HTTP gateway stub and deletes its own sessions after each case.

```bash
createdb -h 127.0.0.1 -p 55432 model_patchbay_business_test
BUSINESS_TEST_DB_URL=jdbc:postgresql://127.0.0.1:55432/model_patchbay_business_test mvn test
```

Only a gateway 422 with `detail=guardrail_payment_card` allows editing a
failed message under the same `turnId`. An unchanged retry reuses the stored
key. A correction replaces the message, hash and key atomically. The ordinary
endpoint forwards the trace in `X-Request-ID`. The stream includes it as
`gatewayRequestId` in the error event when available.

## Not in M4/M5

- Full agent workbench, queues, SLA, RBAC
- LangChain4j/pgvector FAQ retrieval (only if simple FAQ retrieval proves
  insufficient)
- Long-session keyset pagination and archival (M6)
- Production TLS, PII redaction, Trace history list
