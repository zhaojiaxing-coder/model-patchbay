# Model Patchbay Frontend

React 19 + TypeScript + Vite. The browser only calls the Java business API; the
Java service proxies the Python gateway's SSE and Trace.

## Run

Use Node.js 20 or later.

```bash
npm install
npm run dev
```

Vite proxies `/api` to `http://127.0.0.1:18080`. Start the Python gateway and
Java business service first; see `docs/10-m5-frontend.md`.

## Scripts

```bash
npm run test    # SSE parser, API client and DOM page behavior
npm run build   # tsc --noEmit + vite build
```

## Pages

- **客服** supports streaming chat, handoff, and draft ticket editing, confirmation
  and cancellation. Press Enter to send and Shift+Enter for a new line.
  Failed and stopped replies leave the current turn available for retry.
  A `guardrail_payment_card` response restores the input so the user can edit it.
- **网关面板** queries real traces and remembers up to 20 recent request IDs in this
  browser. Chat text and trace payloads are excluded from that history.

## API compatibility

The chat page recognizes `guardrail_payment_card` in HTTP errors and SSE error
frames. For edited retries to succeed, the business API must expose the code
and allow the corrected input to reuse the rejected turn. The current Java
gateway proxy converts its upstream 422 to a generic SSE error and claims the
turn before calling the gateway.

Ticket confirmation sends `{ idempotencyKey, fields }`. The current Java
service accepts that payload and persists the status change only. The card
shows the returned fields and alerts the user when edits were omitted.
