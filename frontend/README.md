# Model Patchbay Frontend

React 19 + TypeScript + Vite. The browser only calls the Java business API; the
Java service proxies the Python gateway's SSE and Trace.

## Run

```bash
npm install
npm run dev
```

Vite proxies `/api` to `http://127.0.0.1:18080`. Start the Python gateway and
Java business service first; see `docs/10-m5-frontend.md`.

## Scripts

```bash
npm run test    # Vitest: SSE parser chunk/CRLF/UTF-8 coverage
npm run build   # tsc --noEmit + vite build
```

## Pages

- **客服**: streaming chat, draft ticket confirm/cancel, handoff.
- **网关面板**: real gateway Trace by request ID; no fabricated metrics.
