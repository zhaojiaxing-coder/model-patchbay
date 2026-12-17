# Model Patchbay 代码架构

> 在线网关迁移至 Go，Java 业务服务不变。Python 保留评测、旧版对照和回退入口。以 [Go 网关契约](go-gateway.md) 为准。

> 本文按 M9 之后的运行代码组织。需求与验收见 [需求规格](00-requirements.md)。第 1–6 节描述现有实现，第 7–12 节保留设计目标和取舍，超出当前实现的部分已标注。

## 1. 系统上下文

```mermaid
flowchart TD
    UI[React 聊天页与网关面板] -->|HTTP / SSE| Java[Spring Boot 业务服务]
    Java -->|认领、完成、重放| DB[(业务 PostgreSQL)]
    Java -->|仅 FAQ 候选| FAQ[本地 Lucene 索引]
    Java -->|有资料的回答或查询 Trace| GW[Go 网关]
    GW -->|预留、结算、幂等、Trace| Ledger[(账本 PostgreSQL)]
    GW -->|逐次预留成功后| Model[Provider 适配器]
```

Java 决定一次对话该做什么。Go 决定一次模型调用如何路由、计费和结束。前端经 Java 的 `/api/traces/{requestId}` 查询网关，只保留最近请求 ID。业务库与账本库各自提交，跨服务没有分布式事务。评测工具另有离线入口，见第 8 节。

## 2. 从需求定位代码

包目录、依赖方向、接口取舍与自动检查见[后端代码结构](15-code-structure.md)。

### 2.1 Go 在线网关与 Python 参考实现

[Go 入口](../services/gateway/online/main.go) 注册 HTTP 路由。[chat.go](../services/gateway/online/chat.go) 协调[入站校验](../services/gateway/online/inbound.go)、[模型选档与计价](../services/gateway/online/internal/routing/)、[账本](../services/gateway/online/internal/ledger/)和[上游调用](../services/gateway/online/internal/provider/)。下表保留 Python 对照。

| 要改什么 | 先读哪里 | 需要保持的边界 |
|---|---|---|
| HTTP 路由与错误响应 | [main.py](../services/gateway/app/main.py)、[schemas.py](../services/gateway/app/schemas.py) | 装配依赖、启动恢复、普通 JSON 或 SSE 响应 |
| 请求准入 | [checks.py](../services/gateway/app/admission/checks.py)、[guardrails.py](../services/gateway/app/admission/guardrails.py) | 先校验参数与 scope，再检查完整消息。拒绝发生在认领、预留和建立 SSE 之前 |
| 选模型和计算预留 | [attempts.py](../services/gateway/app/routing/attempts.py)、[router.py](../services/gateway/app/routing/router.py)、[pricing.py](../services/gateway/app/routing/pricing.py) | 两种协议共用 AttemptPlanner。计算计划不执行扣款，第二次调用单独预留 |
| 普通调用 | [completion.py](../services/gateway/app/execution/completion.py) | 同 scope 同键先查重放。成功后保存响应，Provider 报错时释放并记录失败 |
| 流式调用 | [engine.py](../services/gateway/app/execution/streaming/engine.py) | [lifecycle.py](../services/gateway/app/execution/streaming/lifecycle.py) 决定首段可见内容前能否回退，[accounting.py](../services/gateway/app/execution/streaming/accounting.py) 负责结算和未知用量。[frames.py](../services/gateway/app/execution/streaming/frames.py) 编码 SSE，[io.py](../services/gateway/app/execution/streaming/io.py) 让取消清理等待进行中的账本操作 |
| 账本、Trace、幂等 | [store.py](../services/gateway/app/ledger/store.py) | 事务由 Ledger 管理。[session.py](../services/gateway/app/ledger/session.py) 管理连接、行锁与存活检查，[writes.py](../services/gateway/app/ledger/writes.py) 执行账本状态迁移。[schema.py](../services/gateway/app/ledger/schema.py) 定义表，[traces.py](../services/gateway/app/ledger/traces.py) 与 [idempotency.py](../services/gateway/app/ledger/idempotency.py) 共用调用方的写连接 |
| 对接上游 | [providers/base.py](../services/gateway/app/providers/base.py)、[openai_compat.py](../services/gateway/app/providers/openai_compat.py) | 归一化普通结果、增量、结束信号和错误。未配置的档位使用 FakeProvider |

### 2.2 Java 业务服务

| 要改什么 | 先读哪里 | 需要保持的边界 |
|---|---|---|
| 消息入口 | [SessionController](../services/business/src/main/java/com/modelpatchbay/business/conversation/web/SessionController.java)、[MessageServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/MessageServiceImpl.java)、[StreamingMessageServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/StreamingMessageServiceImpl.java) | 普通返回值、SSE 增量与取消各有适配，业务决策共享 |
| 选动作、生成本地回复 | [MessageWorkflow](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/MessageWorkflow.java)、[IntentPolicy](../services/business/src/main/java/com/modelpatchbay/business/intent/IntentPolicy.java)、[TicketExtractor](../services/business/src/main/java/com/modelpatchbay/business/ticket/model/TicketExtractor.java) | LocalReply 带待保存命令，GatewayAnswer 带本轮证据。只有 GatewayAnswer 走模型 |
| FAQ 与无命中策略 | [FaqServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/faq/FaqServiceImpl.java)、[FaqEvidencePolicy](../services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEvidencePolicy.java)、[LuceneFaqIndex](../services/business/src/main/java/com/modelpatchbay/business/faq/search/LuceneFaqIndex.java) | 一次检索同时提供 Prompt 与来源快照。BM25 分数仅用于排序 |
| 出站请求 | [GatewayRequestFactory](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/GatewayRequestFactory.java)、[ConversationHistoryBuilder](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/ConversationHistoryBuilder.java) | 两种协议共用历史、证据和 metadata。只有普通请求附带网关幂等键 |
| 事务与恢复 | [TurnTransactionServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnTransactionServiceImpl.java)、[SessionServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/SessionServiceImpl.java) | [TurnClaimHandler](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnClaimHandler.java) 处理认领、重试和过期接管。首次返回、重放、轮次查询使用同一响应快照 |
| 工单与转人工 | [TicketServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/ticket/application/TicketServiceImpl.java)、[HandoffServiceImpl](../services/business/src/main/java/com/modelpatchbay/business/handoff/HandoffServiceImpl.java) | 创建草稿或转人工与完成轮次一起提交。确认时由 [TicketFieldPolicy](../services/business/src/main/java/com/modelpatchbay/business/ticket/application/TicketFieldPolicy.java) 校验合并，确认和取消均由 [TicketAudit](../services/business/src/main/java/com/modelpatchbay/business/ticket/application/TicketAudit.java) 校验重放并记录事件 |

## 3. 一条消息如何执行

1. **认领**。两个消息入口调用 `MessageWorkflow.start`，统一计算默认幂等键。操作摘要由 [TurnIdentity](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnIdentity.java) 生成。第一笔事务由 `TurnTransactionService.claim` 锁定会话，检查轮次和重试资格，写入用户消息和认领令牌。已完成的同轮请求直接重放，跳过检索和调用。
2. **决策**。事务结束后，`MessageWorkflow.plan` 先应用业务规则。只有 ANSWER 候选检索 FAQ。空结果触发本地追问或转人工，其他本地动作包括缺字段追问、草稿工单和拒答。
3. **调用**。有证据时，`GatewayRequestFactory` 组装系统资料和经过处理的历史。网关准入后，普通请求在同一事务认领幂等键并预留，流式请求直接准备首个尝试。两条路径逐次预留成功后才允许出站。
4. **完成**。本地动作直接完成，普通回答等待网关响应，流式回答等待成功终帧。第二笔事务校验 PROCESSING、请求哈希、认领令牌，并写入助手消息、会话状态、业务副作用与 `turns.response_json`。事务返回的 `SendMessageResponse` 用作 HTTP 的 `data` 或 SSE 的 `done.response`。
5. **恢复**。上游失败走带令牌的失败更新。连接断开时数据库可能已经提交，客户端通过只读轮次接口确认终态。显式转人工与普通消息的 v2 摘要包含不同的操作类型。识别旧摘要时还要核对原用户消息，避免把正文为 `handoff:abc` 的普通消息与原因是 `abc` 的转人工混淆。显式转人工从完成快照投影累计工单数，普通消息仅记录本轮工单数。旧快照保持原值。

**示例**　“电子发票下载在哪里”命中资料时走网关。“订单 FS123456 申请退款”直接提取工单字段。“星际旅行办理咨询”连续两轮无资料时先追问再转人工，均不产生模型调用。

### 如何验证两个入口仍然一致

- [MessageReplayHttpTest](../services/business/src/test/java/com/modelpatchbay/business/conversation/MessageReplayHttpTest.java) 的 `crossProtocolReplayPreservesTheCommittedTurnAndSideEffects` 交替使用普通和流式接口，把五种动作的首次响应、另一协议的重放与轮次查询逐一对照数据库快照，并检查工单、转人工和出站次数。
- [test_outbound_control.py](../services/gateway/tests/test_outbound_control.py) 的 `test_both_transports_use_the_same_first_attempt_and_budget` 检查两个档位的首次路由、预留、结算和余额。[test_api.py](../services/gateway/tests/test_api.py) 验证普通调用失败释放后，同键重试和重放只结算一次。
- 分别使用独立 PostgreSQL 测试库。Java 需要显式设置 `BUSINESS_TEST_DB_URL` 才会运行数据库集成测试。运行入口见 [业务服务](../services/business/README.md) 和 [网关](../services/gateway/README.md)。

## 4. 状态和动作

| 维度 | 当前值 | 含义 |
|---|---|---|
| 会话 | ACTIVE / WAITING_USER / WAITING_CONFIRM / WAITING_HUMAN / CLOSED | 等待人工或已关闭时拒绝新轮，仍可重放已完成轮 |
| 轮次 | PROCESSING / COMPLETED / FAILED | NOT_FOUND 只出现在查询结果中 |
| 工单 | DRAFT / CONFIRMED / CANCELLED | 确认与取消竞争同一个草稿 |
| 转人工 | REQUESTED / CONNECTED / ENDED | 没有转人工记录时响应使用 `none` 标记 |
| 模型尝试 | RESERVED / SETTLED / RELEASED / UNKNOWN | UNKNOWN 继续占用预算，等待对账 |

### 4.1 完成一轮后的会话状态

| 条件 | 动作 | 会话状态 |
|---|---|---|
| FAQ 命中，模型成功回答 | ANSWER | ACTIVE |
| 首次 FAQ 无资料，或业务缺必填字段 | CLARIFY | WAITING_USER |
| 前一完成轮为无资料追问，本轮再次无资料，或用户明确要求人工 | HANDOFF | WAITING_HUMAN |
| 工单规则命中且所需字段齐全 | DRAFT_TICKET | WAITING_CONFIRM |
| 超范围 | REFUSE | ACTIVE |

业务动作在内部使用 `Action` 枚举，写入消息和响应时使用原有字符串。建单、转人工标志直接从动作推导。普通业务追问不计入 FAQ 连续无命中。

### 4.2 评测标签（设计口径）

`AI_RESOLVED` / `AI_CLARIFIED_RESOLVED` / `AI_ESCALATED_RESOLVED` / `TICKET_DRAFTED` / `HANDOFF` / `REFUSED` / `UNRESOLVED`。

副作用标签：`ticket_created`、`handoff_triggered`、`escalated_model`。

## 5. 数据模型与关联键

- [业务迁移 V1–V3](../services/business/src/main/resources/db/migration) 定义会话、轮次、消息、工单、转人工与两类事件表。按 `(session_id, turn_id)` 定位轮次，`claim_token` 区分同一轮不同执行者。失败码由 V3 引入。本次整理沿用现有表结构与 JSON。
- 网关 [Ledger](../services/gateway/app/ledger/store.py) 维护 `budgets`、`idempotency_keys`、`request_traces`、`attempts`。按 `gatewayRequestId → request_id` 找 Trace，按 `(request_id, attempt_no)` 分辨初次调用和回退。没有出站的本地动作不产生网关请求 ID。
- 普通调用使用 `(scope, idempotency_key)` 重放。业务服务传入的键带会话与轮次信息，流式只用业务轮次重放。网关结算与 Java 完成轮次是两笔独立提交，排查断流时需要分别核对。

## 6. API

### 6.1 网关

- `POST /v1/chat/completions`：OpenAI 兼容，支持 `stream=true`。
  - M6-A 在 scope 校验后、幂等认领/预留和建立 SSE 前检查 `messages[].content`。命中返回 HTTP 422 和 `{"detail":"guardrail_payment_card"}`，零成本 Trace 落库成功时，响应头 `X-Request-ID` 可查同状态的记录。Trace 写入失败仍返回 422，不提供不可查询的请求 ID。Trace 元数据只保留截断且去除 NUL 的标识字段；未路由时 provider、model 为空，不记录消息内容。
  - 普通请求同键正在执行返回 409。重启后缺少重放快照且可能已计费时返回 409、`detail=reconciliation_required` 和原 `X-Request-ID`。该 ID 用于查账，崩溃时可能尚无 Trace。
- `GET /v1/traces/{request_id}`：Trace 详情。
- `GET /v1/balance?scope=default` 查询范围内的预留、已花费与可用余额。
- `GET /health` 检查服务。模型目录和评测触发接口尚未开放。

请求扩展字段（放在 `metadata`）：

```json
{
  "metadata": {
    "session_id": "s_123",
    "task": "faq_answer",
    "prompt_version": "faq-answer@3",
    "scope": "business",
    "max_output_tokens": 256
  }
}
```

### 6.2 业务服务

- `POST /api/sessions`
- `POST /api/sessions/{id}/messages` 遇到网关 422 且 `detail=guardrail_payment_card` 时，返回 422、同名 `code`、提示「请删除银行卡号后重试」并转发可用的 `X-Request-ID`。
- `POST /api/sessions/{id}/messages/stream` 在 SSE 的 `error` 事件携带上述 `code`、`message` 和可用的 `gatewayRequestId`，随后仅发送一次 `done`（`incomplete=true`）。
- 仅上述拦截允许修改失败轮的消息。同一 `turnId` 原文重试沿用原幂等键，改文时在同一事务内按 FAILED 状态和旧认领令牌重新认领、替换请求哈希、幂等键及用户消息。成功后同文重放，未完成前禁止发起下一轮。
- 普通与流式业务请求共享出站历史策略。当前轮原文交给网关全角色检查，旧轮所有角色中的十进制数字确定性替换为 `*`，覆盖本地建单与历史 ANSWER 中的卡号及跨消息分组。数据库和会话 GET 保留原文，Provider 无法使用历史订单号等数字，当前轮重新提供所需数字。
- `GET /api/sessions/{id}`
- `GET /api/sessions/{id}/turns/{turnId}` 查询完成快照或失败码。
- `GET /api/traces/{requestId}` 代理网关 Trace。
- `GET /api/tickets/{id}`
- `POST /api/tickets/{id}/confirm`
- `POST /api/tickets/{id}/cancel`
- `POST /api/sessions/{id}/handoff`

## 7. 路由、回退与成本

Go 网关默认按任务选档。部署时可用 `ROUTING_PROFILE` 选择策略，包括按用户最近两轮的关键词和全部用户消息长度升级。只有评测模式接受请求里的 `force_tier` 和 `route_profile`。非流式请求没有自动回退。下面列出更完整的目标特征和策略。

### 7.1 路由特征（目标）

- 任务类型：`faq_answer` / `ticket_extract` / `intent`
- 输入长度、是否多轮、是否含附件
- 检索证据分数、引用数量
- 输出校验结果、模型置信度
- 模型画像：质量、价格、P95、错误率、健康状态
- 预算：请求预算、租户预算

### 7.2 路由策略（目标）

- 静态基线：任务 -> 固定模型
- 成本优先：满足质量下限的最便宜模型
- 升级：低置信度/校验失败 -> 强模型
- 回退链：主模型 -> 备用 Provider -> 明确失败

### 7.3 流式语义（提交点）

- 首段非空文本或非空工具参数会锁定当前尝试。仅收到工具名称时，上游报错仍允许回退一次。
- 锁定后进入 `STREAMING`，再失败一律 `FAILED`，标记 `incomplete=true`，不拼接第二个模型；
- 正常结束发送终帧（`event: done` + `finish_reason`）；**缺少成功终帧视为断流**；
- 客户端断开：`CANCELLED`，逐跳取消上游、限时关闭连接，流终态只提交一次；
- 迟到 usage 不回改终态，进入账本对账。

### 7.4 成本账本与恢复（已实现）

1. 预留先锁预算行。普通请求有键时在同一事务内认领并写尝试，余额不足整笔回滚。已完成键重放原快照，重复请求不再出站。流式回退独立预留。
2. Provider 调用在事务外。结束事务按预算行、尝试行的顺序加锁，写 Trace 后按 scope、键、原请求 ID 和进行中状态更新认领。写入失败整体回滚。明确失败释放预留并删除本次认领。成功有用量时按整数微单位结算，超出预留的部分单记 `overage_micros`。成功无用量时保留预留并标记 UNKNOWN，两种成功都可重放。
3. 每个网关 Ledger 持有独立 PostgreSQL 会话级 advisory 锁，尝试记录该所有者 ID。启动只恢复所有者连接已断开的 RESERVED，活实例的预留保持 RESERVED。所有者连接丢失后，该 Ledger 拒绝新 reserve，已完成键仍可重放；关闭或崩溃会释放锁。恢复保留预留、幂等认领和 request ID，等待人工对账。
4. 缺失快照且可能计费时不自动重发。确认原调用已终止且未计费后可释放。确认已计费时按账单补结，有可核实的原响应才能恢复快照。详见[恢复步骤](../services/gateway/README.md#recovery)。[事务回归](../services/gateway/tests/test_atomic_completion.py) 在 SQL 更新后、提交前注入异常，并验证重启和同键竞争。

### 7.5 Trace 与账单闭合（目标）

必须串联：`turn_id → request_id → attempt_id → provider_request_id`。  
每次尝试记录：模型/版本、Prompt 版本、usage 来源（provider/估算/未知）、价格版本、提交时间、终止原因（done/failed/cancelled/incomplete）。  
验收：一次回退的两次调用都能定位，已知费用可重算，未知占额可解释。

## 8. 评测架构

两条入口复用 JSONL 样本和基础评分。运行命令见[评测说明](../services/gateway/eval/README.md)。

- [BusinessRunner](../services/gateway/eval/business.py) 逐轮调用 Spring Boot 普通消息 API，回读已提交快照、会话、工单和网关 Trace。Java 负责检索与动作。期望动作、证据和工单标注只用于评分。转人工后停止发送，报告单列跳过轮数。
- [EvalRunner](../services/gateway/eval/runner.py) 通过独立 HTTP 实例对照 Go 网关档位。它不验证 Java 的检索结果或业务副作用。

两种 runner 接受 run ID，默认新建随机 ID；同一 run ID 下以样本及配置指纹锁定输入，输出路径不改变任务身份。网关复用会话 scope 和逐轮幂等键，业务服务以 session 创建幂等键恢复原会话，turn 键由 run、conversation、turn 推导。失败时停在失败轮，重跑依靠已提交快照重建历史。不同 run ID 创建隔离预算与业务会话。两者输出 Markdown 和 JSON。严格业务回归与探索性样本分开执行。多信号路由、人工盲评与 CI 质量门禁仍是[评测目标](02-evaluation.md)。

## 9. 开源组件集成（备选）

| 方向 | 首选 | 用途 | 边界 |
|---|---|---|---|
| 语义缓存 | RedisVL `SemanticCache` | FAQ 稳定答案缓存 | 仅 FAQ；租户/知识库版本过滤；统计误命中 |
| PII | Microsoft Presidio | 输入/输出脱敏 | 中文需自定义 recognizer |
| 对话范围/流程 | NVIDIA NeMo Guardrails | 客服范围、高风险流程 | 不能替代权限与数据库校验 |
| 输出契约 | Guardrails AI | JSON/schema 校验 | 不单独承担注入检测 |
| 红队/回归 | Promptfoo、Garak | CI 安全测试 | 不是运行时拦截 |
| 配额/限流 | 本期不接入 | 多租户配额、限流 | 后续优先复用 LiteLLM/APISIX |

## 10. 风险

| 风险 | 影响 | 缓解 |
|---|---|---|
| 评测集自造、自调、自测 | 结论不可信 | 冻结留出集；双人标注；报告方差 |
| 业务服务范围膨胀 | 拖回“客服系统” | 业务服务只做会话/FAQ/工单/转人工 |
| 多语言栈维护成本 | 进度变慢 | 明确边界：Python 网关、Java 业务、TS 前端 |
| 流式取消实现复杂 | 资源泄漏/重复计费 | 状态机 + 故障注入测试 |
| 开源组件引入过重 | 偏离核心 | E/F/G 只做可选模块，不阻塞 MVP |
| Provider 成本 | 实验费用 | 硬预算、便宜模型基线、缓存/限流 |

## 11. 已定决策（ADR 摘要）

- **ADR-001**：在线网关用 Go，Python 保留评测和参考实现；业务服务用 Java Spring Boot；前端用 TS。
- **ADR-002**：不做纯网关，绑定智能客服业务；业务只是 workload，差异化在网关。
- **ADR-003**：MVP 差异化 A+B+C，D 支撑；E/F/G 后置。
- **ADR-004**：工单规则 B：普通对话不建单；明确业务办理建单；低置信度/无法解决建草稿工单。
- **ADR-005**：状态用正交区域 + 决策表；MVP 每区 3–5 态，不做无人消费的状态。
- **ADR-006**：Java 业务服务默认 Spring Boot + HTTP。LangChain4j 仅用于 FAQ 文档入库、chunking、embedding、pgvector 检索、可选 rerank；不使用其 `ChatLanguageModel` 直接调 LLM（避免绕过网关路由/成本/Trace），不使用 `ChatMemory` 与业务库消息双写，不承担 tool calling 编排。Spring AI / Spring AI Alibaba 不作为默认选择。
- **ADR-007**：tool calling 只做跨 Provider 归一化，不执行工具、不做沙箱。

## 12. 与现成网关的差异（设计定位）

| 方案 | 已覆盖 | 我们的差异 |
|---|---|---|
| LiteLLM | 统一接口、多 Provider、fallback、budget、semantic cache | 路由由评测集和门禁驱动；流式首 token/断流/取消语义可断言；成本账本按 attempt 对账 |
| APISIX / Envoy AI Gateway | 边缘限流、鉴权、可观测、部分模型路由 | 不做边缘网关，做应用侧 LLM 控制面；评测与 Prompt 门禁是核心 |
| 自研最小网关 | — | 只保留 2 家 Provider，把深度放在路由评测、流式失败和对账 |

面试时必须能回答：“为什么不用 LiteLLM？”  
答案：**LiteLLM 解决的是统一接入和通用路由；本项目解决的是特定客服任务上的质量-成本决策，以及可验证的流式失败与计费语义。** 用 LiteLLM 做基线对比，而不是假装它不存在。

## M7 FAQ 证据与来源

Java `FaqCorpus` 从 classpath `faq/knowledge.tsv` 加载唯一 ID、版本、标题、关键词、正文，启动时检查格式和重复 ID。语料标明演示政策，不代表真实商家承诺。查询以 NFKC、小写、去空白归一化，按匹配关键词长度累加、ID 稳定排序，返回最多 3 条。这是可复跑的关键词基线，不宣称语义检索能力。

M8 将默认检索替换为下文的 Lucene 全文检索，M7 算法保留在 `keywordSearch`，仅用于同语料对照。

普通与流式先生成一次不可变 `FaqEvidence`，同一对象的 Prompt 提供给网关，资料快照用于响应的 `sources` 数组：`{id,title,version,content}`。这些资料是生成时提供的候选证据，并未验证模型逐句采用或忠实于资料。来源由业务服务生成，忽略 Provider 声称的来源字段。M7 的空资料 Prompt 作为历史基线保留。M9 起无命中在业务层完成，不再向网关发送该 Prompt。

`sources` 随既有 `turns.response_json` 原子保存，无新增迁移。普通 HTTP、SSE `done.response`、同轮幂等重放与会话 GET 的 assistant 消息均返回原快照；重放不检索新版本。流式中断不发送完整回答的来源卡片。前端每条完成回答可展开资料正文、ID、版本，展示名称为“参考资料”，不把候选资料称为事实核验。知识库只读取随应用发布的本地文件，本期没有上传入口、embedding API、向量库或额外外部调用。

## M8 FAQ 全文检索

`FaqServiceImpl` 通过 `FaqCorpus` 加载语料并构造证据，基础设施层 `LuceneFaqIndex` 负责中文分词、索引与检索。Lucene 10.6.1 的 core、analysis-smartcn（传递引入 analysis-common）统一版本；不新增常驻搜索服务。启动时按来源 ID 排序，将标题、关键词和正文建入 `ByteBuffersDirectory`，关闭 writer 后共享不可变 reader/searcher。关闭服务时 `@PreDestroy` 释放资源，读写锁防止关闭与检索交错，关闭可重复执行。

查询先截取最多 4096 个 UTF-16 单位、NFKC 和小写归一化，使用 `SmartChineseAnalyzer` 与索引一致分词，剔除泛问词与非字母词项，最多 32 个不同词项。不解析用户查询语法。每个词项在标题、关键词、正文以 3:2:1 权重查询，各字段取最佳分并加 0.1 tie-break；词项间求和，至少匹配一半向上取整。BM25 使用 k1=1.2、b=0.75；返回 Top 3，同分以 ID 稳定排序。分数仅是相关性排序值，不是置信概率。

知识库从 4 条增加到 14 条：保留旧资料 ID/版本/正文，新增 10 条 `2026-12-demo-v2` 资料。资料由项目编写、标明“演示政策”，没有把模拟退款时效等描述当作外部权威政策。该索引不做语义扩展、指代消解或蕴含验证；正文词重合仍会误命中，最少词项覆盖可能漏掉长问句。未来升级须在固定标注集上比较召回与无关命中，不能用相关性分数阈值推导回答正确率。

## M9 无命中业务决策与结果恢复

在已有意图规则选择 ANSWER 后，业务层只检索一次，将同一份 `FaqEvidence` 用于共享的 `FaqEvidencePolicy` 和网关请求。无命中时第一次本地 CLARIFY，状态 WAITING_USER；若前一完成轮是 CLARIFY 且 decisionReason=faq_no_evidence，本次仍无命中则本地 HANDOFF，状态 WAITING_HUMAN。命中或其他业务动作自然打断连续判断；没有独立累计计数器。只检查是否为空，不把 BM25 分数当置信度。普通与流式使用相同纯决策函数。

`TurnTransactionService.claim` 在 session 行锁事务内认领轮次并读取前一已完成结果，结果写入 `TurnClaimResult.previousFaqMiss`。重放先返回持久化响应，不再检索或做决策。完成事务校验 hash、PROCESSING、claim token，保存 assistant、业务状态、handoff、审计和 response_json。自动转人工传 system actor，手动/明确用户请求传 user；任何写入失败整体回滚，再以原文认领重试。WAITING_HUMAN/CLOSED 拒绝新轮，已存在的完成轮仍可重放。

无命中不会进入网关，不产生 sources 或 gatewayRequestId，流式只发一帧成功 done.response。此时即便输入为卡号，也没有出站 Guardrail 422；本地历史继续受旧轮数字遮蔽策略保护。命中资料后需要出站时仍执行网关 Guardrail，覆盖卡号拒绝与同轮改文恢复。

响应增加可空 decisionReason，沿用 response_json 无需迁移。命中 ANSWER、业务追问和 HANDOFF 的原因在普通/流式初次响应与重放中一致。新增只读轮次接口返回 NOT_FOUND/PROCESSING/FAILED/COMPLETED，仅完成状态返回完整响应。前端断流/取消后先查询服务端终态，完成则恢复消息、来源、工单和转人工并推进轮次；未知则锁定输入/转人工，显示同步按钮；FAILED/NOT_FOUND 只允许原文重试。NOT_FOUND 可能与尚未提交的旧请求交错，因此不允许立即改文。

第一次本地追问在页面显示“等待补充信息”，自动转人工显示“等待人工接入”并禁用聊天。内部原因码不直接展示给客户。HTTP 断开可能发生在数据库提交后，所以客户端取消不等价于业务回滚；只读恢复用于收敛这种未知终态。

M9 恢复补充：轮次查询增加可空 failureCode，仅 FAILED 且已知 guardrail_payment_card 时返回该码，以恢复删除卡号后同轮发送的能力。PROCESSING/查询失败时提供“按原文重试”，复用原消息对；后端仍由活跃409或过期claim token接管决定是否执行。普通FAILED/NOT_FOUND保持原文约束，避免迟到提交与改文交错。

普通 Java 消息使用由会话 ID、轮次和业务幂等键派生的网关键，共用预算范围内的不同会话可以独立使用相同客户端键。原文重试依旧复用该轮对应的出站键。
