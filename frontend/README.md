# Model Patchbay Frontend

React 19 + TypeScript + Vite. The browser only calls the Java business API. The
Java service proxies the Python gateway's SSE and Trace.

## Run

Use Node.js 20 or later.

```bash
npm install
npm run dev
```

Vite proxies `/api` to `http://127.0.0.1:18080`. Start the Python gateway and
Java business service first. See [the setup guide](../docs/10-m5-frontend.md).

## Scripts

```bash
npm run test    # SSE parser, API client and DOM page behavior
npm run build   # tsc --noEmit + vite build
```

## Pages

- **客服** supports streaming chat, handoff, and draft ticket editing. Select an
  example to fill the composer, then press Enter to send or Shift+Enter for a new
  line. Scroll up to pause automatic scrolling. Use **回到最新消息** to resume.
  After a dropped or stopped reply, the page checks whether the turn completed.
  Retry with the original text if the result is still unavailable. A card
  rejection allows editing before retry.
- **网关面板** shows the selected Trace, including recorded cost, latency, and
  routing. The browser remembers up to 20 recent request IDs, including IDs
  from SSE error frames. History excludes prompts and Trace payloads.
- On narrow screens, navigation moves above the workspace. Session details and
  tickets appear below chat. Switching pages preserves the mounted chat and
  each ticket's pending edits. Reloading starts a new session.

## API behavior

Java forwards the gateway's HTTP 422 `guardrail_payment_card` rejection as
an SSE `error` with an optional `gatewayRequestId` followed by `done(incomplete)` on the
streaming endpoint. The client also recognizes an HTTP 422 with the same code.
Remove the card number and resend with the same turn ID.

Ticket confirmation sends `{ idempotencyKey, fields }` with only the edited
fields. Java merges and saves them. The card displays the returned values.
A retry with unchanged edits reuses the same key. Cancellation sends only
`{ idempotencyKey }`. Each ticket stays mounted across later FAQ turns and
new drafts in the same session.

FAQ replies can expand the references supplied for generation, including
text, IDs and versions. An empty retrieval prompts for more detail. A second
consecutive miss requests human assistance.
