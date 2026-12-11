# M2 流式架构调研

> 日期：2026-12-11。结论用于 M2：SSE 流式、首 token 前回退、半途断流、取消、背压、费用结算。

## 1. 结论

- 采用 **FastAPI `StreamingResponse` + 异步生成器**；上游用 `httpx.AsyncClient.stream` 逐块读取。
- **自研**首内容提交点、回退规则、SSE 终帧、费用结算和契约测试。
- LiteLLM / Envoy AI Gateway 只作为 provider 适配或网络代理候选；接入前必须通过本项目契约测试，不能把关键语义交给默认行为。

## 2. 首内容提交点

“首 token”定义为**首个非空、对客户端可见的语义内容**：

- 非空文本 delta：算提交；
- tool call 的参数增量：算提交；
- 仅有 role、空 delta、模型元数据、内部心跳：不算提交。

HTTP 响应头发出去后，状态仍可处于 `PRE_CONTENT`；此时上游报错可以回退一次。  
一旦提交，不能再改 HTTP 状态码，只能发 `error` 事件并以 `done(incomplete=true)` 结束。

## 3. 状态机

```text
PRE_CONTENT --首个可见内容--> COMMITTED --正常终帧--> DONE
     |                              |
     |--上游失败且未重试--> RETRY --> PRE_CONTENT（只允许一次）
     |--客户端取消--> CANCELLED
     |--上游失败且已重试--> FAILED
COMMITTED --上游断流/失败--> INCOMPLETE
```

规则：

- 首内容前失败：最多回退一次；
- 首内容后失败：不拼接第二个模型，发 `error` + `done(incomplete=true)`；
- 客户端断开：取消上游任务、关闭 httpx 流、结算已产生费用；
- 上游没发成功终帧就 EOF：判定 `incomplete`，不能推断成功。

## 4. SSE 协议（Java 消费约定）

统一 JSON envelope，至少包含 `request_id`：

```text
event: delta
data: {"request_id":"...","content":"..."}

event: error
data: {"request_id":"...","code":"upstream_timeout","message":"..."}

event: done
data: {"request_id":"...","finish_reason":"stop","incomplete":false,
       "usage":{"prompt_tokens":10,"completion_tokens":5},"cost":0.0001}
```

- `done` 是唯一成功/不完整终帧；
- 正常结束必须收到 `done`；EOF 前没收到 → Java 标记 incomplete；
- **建立流之前**的错误（鉴权、scope、预算、参数）用 HTTP 状态码 + JSON 错误体；
- **一旦返回 `StreamingResponse`**，Provider 错误统一用 `event: error` + `done(incomplete=true)`，不再尝试修改 HTTP 状态码；
- Java 超时/取消应关闭响应体；网关检测断连后取消上游。

## 5. 取消与背压

- 共享 `httpx.AsyncClient`，设置连接池上限、获取连接超时、首内容超时、流间隔超时。
- 慢客户端：逐块 `await send` 形成自然背压；不要无界队列。
- 如果解耦读取/发送，队列必须有界；满时暂停上游读取或取消请求。
- 连接池满：快速失败并返回可重试错误，不能无限等待。
- 客户端取消后断言：上游断开、httpx 流关闭、连接池可复用、账本记录已产生 usage。

## 6. 费用结算

- 已知 usage：按实际结算；
- 未知 usage：保留预留，标 UNKNOWN，后续对账；
- 取消/断流：不能当零费用；记录 `usage_source`、终态、失败阶段；
- 首内容前回退：两次尝试分别记账；
- `actual > reserved`：按 M1 规则记 `overage_micros`，不击穿预算。

## 7. 必须写的契约测试

1. 假上游先发 role 帧、再返回 429：断言回退恰好一次。
2. 假上游发文本或 tool 参数增量后断开：断言没有回退，终态 incomplete。
3. 客户端取消：断言上游断开、连接关闭、账本记录状态与已产生 usage。
4. 假上游发 delta 后不发终帧并关闭：断言客户端收到 EOF、无成功终帧、判定 incomplete。
5. 慢消费者：断言有界缓冲不增长、没有额外预读。
6. 首内容前超时、半途断流、缺 usage：分别断言错误码/终态/账本状态。

测试层次：

- `httpx.ASGITransport` 做应用级请求断言；
- 真实 Uvicorn + 网络客户端测断连/背压，因为内存传输未必模拟真实 socket 取消。

## 8. 与 LiteLLM / Envoy 的边界

| 方案 | 可用能力 | 不能替代 |
|---|---|---|
| LiteLLM | provider 适配、流式失败处理、首内容前重试/回退 | 本项目的提交点定义、SSE 终帧、费用语义、契约测试 |
| Envoy AI Gateway | 代理层超时、连接池、路由、通用重试 | LLM 文本/tool 参数是否已提交、业务级计费 |

结论：保留 FastAPI/httpx 主链路，自研 M2 状态机与事件协议；复用组件时只接入通过契约测试的能力。

## 9. M2 实现顺序

1. `streaming` 状态机 + SSE 事件编码；
2. `httpx` 上游流式读取 + 超时 + 取消；
3. 首内容前回退一次；
4. 终帧/断流/incomplete；
5. 账本：已知 usage、未知 usage、取消结算；
6. 契约测试 + 故障注入；
7. Java SSE 消费约定（M4 再实现）。
