# AGENTS.md

本文件是 AI agent 在本仓库工作时的硬约束。开始任何任务前，先读：

1. `docs/00-requirements.md`（范围与验收）
2. `docs/01-architecture.md`（边界与不变量）
3. `docs/02-evaluation.md`（评测口径）
4. `docs/05-engineering-standards.md`（代码规范）
5. `docs/06-review-workflow.md`（评审流程）

需求与代码冲突时，先改文档再改代码。

## 1. 项目定位

Model Patchbay 是面向智能客服的 LLM 网关：

- 评测驱动路由（便宜模型 / 强模型）；
- 流式故障语义（首 token 前回退、半途断流、取消）；
- 调用成本对账（预留、结算、未知用量、恢复）；
- 智能客服只是 workload，不是项目主线。

面试/简历表达时先说网关，再说客服；不要把自己描述成“又一个客服系统”。

## 2. 当前状态

- **M1–M5 已完成**：网关统一接口与 Provider 适配、静态路由、PostgreSQL 账本、Trace、SSE 流式故障语义、评测闭环、Java 业务服务和 React 前端均已实现。
- 当前工作聚焦于结构维护、协议值收敛和验证，不在本轮扩展新功能或后续里程碑。

不要在本轮任务里顺手实现后续里程碑；不要扩大范围。

## 3. 目录与职责

```text
services/gateway/online/  Go 在线网关及隔离评测实例
services/gateway/eval/    Python 评测与 Worker
services/gateway/app/     Python 参考实现和回退入口
services/business/  Java Spring Boot 业务服务
frontend/           React + TS（后续）
docs/               需求、架构、评测、开源选型、面试、规范
scripts/            本地 Postgres、镜像 fallback
```

## 4. 设计边界（必须遵守）

- **所有在线 LLM 调用走 Go 网关**；Java 业务服务不得直接调用 Provider。
- **Java 侧不使用 LangChain4j `ChatLanguageModel` / `ChatMemory` / tool calling 编排**；LangChain4j 只允许用于 FAQ 文档入库、chunking、embedding、pgvector 检索、可选 rerank。
- **tool calling 只做跨 Provider 归一化**，网关不执行工具、不做沙箱。
- **M1 只做非流式**；SSE 属于 M2，不要在 M1 代码里临时拼接。
- **MVP 不做**：多租户计费、语义缓存、Guardrail、配额/公平调度、工具沙箱、K8s。
- 具体版本不作为设计约束；接口、边界和验收标准优先，遇到兼容问题再换。

## 5. 账本不变量（P0）

- 每次出站前必须先 reserve；重试/回退也必须逐次 reserve。
- `spent + reserved <= limit` 必须始终成立。
- `settle` 的 `actual > reserved` 时，只记 `reserved` 到 spent，超出部分记 `overage_micros`，不得让预算变负。
- 未知 usage 必须 `mark_unknown`，保留预留，不得按 0 结算。
- settle / release / mark_unknown 必须在事务内完成，并锁定预算行再锁 attempt 行。
- 同一 `(request_id, attempt_no)` 重复结算只生效一次。
- 客户端幂等键存在时，重试必须复用已完成的响应，不能重复调用 Provider。

## 6. 代码质量

### Go 在线网关

- 入口和测试矩阵见 docs/go-gateway.md。普通与评测实例共用路由、流式和账本实现。

### Python 参考网关

- Python 3.12，完整类型标注；Pydantic 模型做边界校验。
- 金额只使用整数微单位（micros）；禁止在账本里用 float。
- 异步端点中不得直接执行阻塞 DB 调用；使用 `run_in_threadpool`。
- Provider 适配器必须把 HTTP 错误、非法 JSON、缺字段归一化为 `ProviderError`；缺 usage 返回 `usage_source="unknown"`。
- 所有外部输入（metadata、scope、max_output_tokens、idempotency_key）必须校验。
- 新增错误路径必须同时处理：释放预留、写 Trace、失败幂等键。

### Java 业务服务

- Java 21 + Spring Boot；业务逻辑用普通 Service/Repository，不引入 AI 编排框架。
- 通过 HTTP/SSE 调用网关；超时、重试、幂等键由业务服务显式配置。
- FAQ RAG 只在需要 Java 侧 embedding/向量检索时引入 LangChain4j，并封装在 `faq` 包内。
- 工单状态机、幂等键、审计日志是业务服务的第一优先级。

### 前端

- React + TypeScript + Vite；聊天页 + 一页网关面板即可。
- 不把 Provider key 放在前端；不直接调用 Provider。
- 流式消费必须处理 `incomplete` / 断流 / 取消。

## 7. 测试与验证

```bash
./scripts/dev-postgres.sh start
cd services/gateway
.venv/bin/pytest -q
.venv/bin/ruff check app tests
```

- 每个 bug fix 必须有回归测试；每个 P0/P1 finding 必须有对应断言。
- 并发测试使用 barrier；不要只靠“跑两次没挂”。
- 测试使用唯一 scope；不得依赖固定 `req_1`；测试结束清理测试 scope。
- 测试不得调用真实 Provider；用 FakeProvider / CaptureProvider。
- “pytest 通过”不等于账本正确；必须显式断言预算不变量。

## 8. Review 流程

默认使用三角色流程：

1. **Planner**（高水平模型）：风险地图、P0/P1/P2 checklist、证据要求。
2. **Executor**（经济模型）：跑测试、读代码、收集带 `file:line` 的 findings，只读不改。
3. **Final Reviewer**（高水平模型）：逐条 `CONFIRMED / PLAUSIBLE / REJECTED`，P0/P1 独立重读代码。

模型档位：默认 `high`；简单任务 `medium`；`max` 只用于高难复杂问题，并预估耗时。

Finding 必须包含：触发条件、`file:line`、影响、已有/缺失测试、复现命令、置信度。没有证据的推断标 `NEEDS-VERIFICATION`。

详见 `docs/06-review-workflow.md`。

## 9. Git 与提交

- 提交前运行 `pytest` + `ruff`。
- 只暂存明确路径；不要 `git add -A`。
- 提交信息：`<type>(scope): 中文摘要`，正文说明原问题、为什么这样改、影响。
- 不提交 `.env`、`.venv`、`.pgdata`、`*.egg-info`、真实 key。
- 推送前确认远端和分支；推送后核对提交。

## 10. 安全

- 密钥只放环境变量；不写入仓库、日志、Trace。
- 日志和 Trace 不记录完整 prompt / 用户隐私；需要时脱敏。
- 不执行不可信代码；工具执行沙箱不在当前范围。
- 不删除真实数据；测试数据用唯一 scope 并清理。

## 11. 已知风险 / 待办

- M2 SSE 语义：首 token 提交点、半途断流、取消传播、背压。
- 真实 Provider 的超时/畸形响应尚未覆盖。
- scope 权限、currency 一致性、预算更新语义仍是 P2。
- 测试库清理、连接池生命周期、DDL 约束仍需补齐。
