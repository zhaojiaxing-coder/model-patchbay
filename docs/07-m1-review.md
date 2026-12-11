# M1 Review 记录

> 日期：2026-12-11。流程：Planner（`gpt-6.2-astra` high）→ Executor（`deepseek-flash`）→ Final Reviewer（`gpt-6.2-astra` high）。

## 1. 范围

M1：FastAPI 非流式 `/v1/chat/completions`、两家 OpenAI 兼容 Provider 适配（默认 FakeProvider）、静态任务路由、PostgreSQL 成本账本、Trace、余额接口、pytest。

不审：SSE、fallback、Java 业务服务、评测集。

## 2. Final Reviewer 结论

10 条 findings 全部 CONFIRMED，无实质误报。

| 编号 | 问题 | 状态 |
|---|---|---|
| P0-1 | `settle` 不校验 `actual <= reserved`，预算可被击穿为负 | 已修：超出部分记 `overage_micros`，spent 只加 reserved |
| P1-1 | `max_output_tokens` 未传给 Provider；中文 prompt 估算偏低 | 已修：传 `max_tokens`；prompt 按 1 token/字符保守估算 |
| P1-2 | 非 `ProviderError` 异常逃逸，预留泄漏 | 已修：适配器归一化非法 JSON/字段；主流程兜底释放 |
| P1-3 | 缺失 usage 按 0 结算 | 已修：返回 `usage_source=unknown`，`mark_unknown` 保留预留 |
| P1-4 | 启动恢复未接入 | 已修：lifespan 将 RESERVED 标为 UNKNOWN |
| P1-5 | settle 与 Trace 非原子；无幂等键 | 部分修复：settle 与 Trace 同事务；新增 idempotency key 重放 |
| P2-1 | currency/limit 一致性未校验 | 部分修复：reserve 校验币种；预算更新语义仍待补 |
| P2-2 | scope 客户端可指定，未初始化返回 500 | 已修：未初始化 scope 返回 404 |
| P2-3 | 测试并发/状态覆盖不足 | 已修：补超预留、币种、重复结算、幂等、unknown usage、max_tokens、启动恢复 |
| P2-4 | 导入即连库建表、无 CHECK 约束 | 部分修复：去掉模块级 app；DDL 加非负 CHECK |

## 3. 新增不变量断言

- `spent + reserved <= limit`；
- `actual > reserved` 时 `overage_micros = actual - reserved`，spent 只加 reserved；
- 重复 settle 幂等；
- release after settle 被拒绝；
- 同一幂等键重试返回同一响应，不重复扣费；
- 缺少 usage 时预留保留，Trace 标 `ok_unknown_usage`；
- 启动时 RESERVED → UNKNOWN。

## 4. 测试结果

```text
22 passed
ruff check: All checks passed
```

## 5. 残留风险

- 真实 Provider 的超时、畸形响应、流式断流未覆盖（M2）。
- scope 权限、currency 完整一致性、预算重配置语义仍为 P2。
- 测试库仍共用开发库；后续应隔离并清理测试 scope。
- API key 需通过环境变量注入；仓库不保存真实 key。
