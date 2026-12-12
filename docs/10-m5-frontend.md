# M5：流式前端与网关面板

M5 把 M1–M4 的能力接到一个可操作的界面上：客服聊天页消费 SSE，草稿工单可在本地编辑并确认/取消，转人工后停止对话；网关面板展示真实 Trace。

## 边界

```text
React 19 + TS + Vite
        |  /api/*
Java 业务服务（会话、turn claim、工单、转人工）
        |  /v1/chat/completions (stream)
Python 网关（路由、SSE、回退、账本、Trace）
```

浏览器**只访问 Java 业务服务**。Java 继续负责：

- turn 的 claim / complete / fail；
- 同一 turn 的幂等与并发控制；
- FAQ 上下文、意图判定、工单和转人工持久化；
- 把网关 SSE 转成业务事件，并在流结束后落库。

不让浏览器直连网关，是为了避免绕过 turn 状态机和业务副作用。

## 接口

### `POST /api/sessions/{sessionId}/messages/stream`

请求与普通消息相同：

```json
{
  "turnId": 1,
  "content": "退款多久到账？",
  "idempotencyKey": "client-generated-uuid"
}
```

响应为 `text/event-stream`：

| event | data | 说明 |
| --- | --- | --- |
| `delta` | `{"content":"..."}` | 模型增量文本，可能多次 |
| `done` | `{"response":{...}}` | 业务完成，`response` 与普通消息接口一致 |
| `error` | `{"code":"...","message":"..."}` | 上游或持久化失败 |
| `done` | `{"incomplete":true}` | 失败/取消的终止帧，前端应标记不完整 |

正常流只发一个 `done(response)`；失败流发 `error` 后发 `done(incomplete)`。

### `POST /api/tickets/{ticketId}/confirm`

前端发送 `{ idempotencyKey, fields }`。在当前 Java 实现中，确认只更新状态，
提交的 `fields` 不写入工单。页面以返回的字段为准，发现编辑未保存时会提示。
取消继续使用 `{ idempotencyKey }`。

### `GET /api/traces/{requestId}`

代理 Python 网关的 Trace，返回 `request_id / task / route_reason / provider / model / cost / latency_ms`。面板只展示真实 Trace，不生成演示数据。

## 流式状态机

- 首 token 前：网关负责一次回退；Java 不重复实现。
- `delta` 到达后：Java 只转发，不提前落 assistant 消息。
- `done`：Java 聚合文本并调用 `TurnService.complete`，然后发 `done(response)`。
- `error` / EOF / `incomplete`：Java 调用 `TurnService.fail`，发 `error + done(incomplete)`。
- 客户端取消：关闭 SSE 发射器，取消进行中的 `sendAsync`，关闭已到达的响应体和网关流，并将 turn 标为 FAILED。
- 完成与取消竞争：由同一个 `terminal` CAS 决出唯一赢家，完成路径先抢终态再写库。

网关 M2 不支持“流式 + idempotency_key”，Java 流式请求不传该字段；幂等由 `turns(session_id, turn_id, idempotency_key)` 保证。

## 前端

- `ChatPage`：流式 delta 累积、工单卡片、确认/取消、转人工后禁用输入。
- `GatewayPage`：输入 request_id 或选择最近请求，展示真实 Trace。浏览器仅保留最近 20 条请求 ID，可逐条移除。
- `App`：聊天页保持挂载，切 tab 保留会话和流式请求。网关面板打开时查询最近请求。
- SSE parser 支持跨 chunk、多帧、CRLF、UTF-8 中文和尾部未空行帧。缺少 `done` 的 EOF 视为断流。

## 运行

```bash
# 1. PostgreSQL（仓库根目录）
./scripts/dev-postgres.sh start

# 2. Python 网关
cd services/gateway
GATEWAY_DATABASE_URL=postgresql://$USER@127.0.0.1:55432/model_patchbay \
.venv/bin/uvicorn app.main:create_app --factory --port 8000

# 3. Java 业务服务
cd services/business
DB_URL=jdbc:postgresql://127.0.0.1:55432/model_patchbay_business \
DB_USERNAME=$USER DB_PASSWORD= \
GATEWAY_BASE_URL=http://127.0.0.1:8000 \
mvn spring-boot:run

# 4. 前端
cd frontend
npm install
npm run dev
```

网关启动时确保 `default` 与 `business` 两个预算 scope；可用
`GATEWAY_BUSINESS_SCOPE` / `GATEWAY_BUSINESS_BUDGET` 覆盖。前端 Vite 把
`/api` 代理到 `127.0.0.1:18080`。

## 验证

- Java：`mvn -q test`，18 个测试，覆盖流式取消竞态、响应体关闭、读阻塞关闭、完成/取消终态。
- 前端：`npm run test`（SSE parser、API 客户端和 DOM 页面行为）、`npm run build`（tsc + Vite）。
- 浏览器 smoke：流式回复、工单确认、转人工禁用输入、网关面板 Trace、切 tab 保持会话。
- 手动截图：`m5-chat.png`（本地 scratch，未入库）。

## 不在 M5

- 登录/RBAC、生产 TLS、PII 脱敏。
- 服务端 Trace 列表接口、分页、归档。
- 真实模型对比报告的在线图表；评测报告仍由 M3 CLI 生成。
- 完整坐席工作台。
