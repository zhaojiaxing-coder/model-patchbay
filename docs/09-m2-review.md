# M2 Review 记录

> 日期：2026-12-12。流程：Planner（`gpt-6.2-astra` high）→ Executor（`deepseek-flash`）→ Final Reviewer（`gpt-6.2-astra` high）。

## 1. 范围

M2：`POST /v1/chat/completions` 的 SSE 流式、首内容提交点、首内容前单次回退、半途断流/缺终帧、取消、账本、SSE 契约。

不审：Java 业务服务、前端、评测集、真实 Provider 联调。

## 2. Review 结论

M2 初版发现 7 项问题，Final Reviewer 全部确认；修复后复核通过，**33 passed，ruff 全绿**。

| 编号 | 问题 | 状态 |
|---|---|---|
| M2-1 | 首内容提交点把 tool id/name 误判为已提交 | 已修：`StreamEvent.visible`；只有非空文本或 tool arguments 才算 |
| M2-2 | `_finish` 过早 `closed=True`，账本失败时跳过清理 | 已修：账本成功后才关闭 |
| M2-3 | 取消清理可能与 fallback reserve 竞态，留下 RESERVED | 已修：`_run_ledger` 跟踪账本任务；清理先等待再 `mark_unknown` |
| M2-4 | SSE 畸形 `choices/delta/tool_calls` 抛非 `ProviderError` | 已修：类型校验并归一化为 `ProviderError` |
| M2-5 | UNKNOWN 与 Trace 分两次写 | 已修：`mark_unknown(trace=...)` 同事务 |
| M2-6 | 非 `ProviderError` 异常没有统一终帧 | 已修：外层异常处理 + `terminal_sent` 保证最多一个 done |
| M2-7 | 首内容前 HTTP 错误契约与 `StreamingResponse` 冲突 | 已修文档：流建立前用 HTTP 状态码；建立后统一 SSE `error + done(incomplete=true)` |

## 3. 新增契约测试

- tool id/name 后 429 → 允许回退；
- tool arguments 后 429 → 不回退，`done(incomplete=true)`；
- 非 `ProviderError`（ValueError）→ 恰好一个 `error` + 一个 `done`；
- fallback 慢 reserve 期间取消 → 没有 RESERVED，存在 UNKNOWN；
- 正常流、首内容前回退、半途断流、缺终帧、unknown usage、幂等键拒绝、scope 404。

## 4. 测试结果

```text
33 passed
ruff check: All checks passed
```

## 5. 残留风险（P2）

- `_cleanup_after_disconnect` 在 `mark_unknown` 失败时抑制异常并关闭；DB 故障时可能留 RESERVED，依赖启动恢复。需要补“清理失败可观测”测试。
- OpenAI 适配器每个流新建 `AsyncClient`；共享连接池、连接上限、慢消费者背压和真实 socket 取消仍未验证。
- 首内容前 ProviderError 直接 release；若 Provider 实际已计费但没有 usage，费用可能漏记。需要结合 Provider 错误分类决定 release / UNKNOWN。
