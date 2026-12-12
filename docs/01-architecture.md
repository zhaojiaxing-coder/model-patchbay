# Model Patchbay 架构设计 v1.0

> 状态：v1.0。与 `docs/00-requirements.md` 配套；已合并 2026-12-11 的三份技术评审。
> 框架/库版本不作为约束；以接口、边界、验收断言为准。

## 0. 评审后关键变更

- 状态机简化：MVP 每个区域 3–5 个状态，完整状态图后置。
- 流式语义前置：明确 SSE 提交点、终帧、取消与结算的单一终态。
- 成本账本前置：每次出站前划拨费用上界，按 `attempt_id` 幂等结算。
- Trace 串联 `turn_id → request_id → attempt_id → provider_request_id`。
- 路由区分调用前信号与调用后信号；流式提交后只能在下一轮升级。
- 里程碑改为 M1 网关 → M2 流式 → M3 评测 → M4 业务 → M5 前端。

## 1. 系统上下文

```text
客户
  |
  v
TS 前端（聊天页 / 工单卡片 / 网关面板）
  |
  v
Java 业务服务（Spring Boot）
  |  - 会话、消息
  |  - 意图识别
  |  - FAQ 检索
  |  - 工单抽取与状态机
  |  - 低置信度策略
  v
Python FastAPI 网关
  |  - 统一 API / SSE
  |  - Provider 适配
  |  - 路由 / 回退 / 熔断
  |  - 成本账本
  |  - Trace
  |  - 评测与 Prompt 版本
  v
Provider A（便宜） / Provider B（强）
```

**职责边界**

- Java 服务决定“业务上要不要建单/转人工”；网关不承载业务规则。
- 网关决定“用哪个模型、怎么失败、花多少钱”；Java 服务不直接调用 Provider。
- 前端只消费 Java 服务的接口；网关面板按需直连网关只读接口。

## 2. 组件

### 2.1 Python 网关

| 模块 | 职责 |
|---|---|
| `api` | OpenAI 兼容接口、SSE、鉴权、请求校验 |
| `providers` | Provider Adapter：鉴权、请求/响应归一化、usage 解析 |
| `router` | 任务分类、特征提取、模型选择、路由原因 |
| `resilience` | 超时、重试预算、熔断、fallback 链 |
| `streaming` | SSE 状态机、首 token 边界、取消传播 |
| `ledger` | 预算预留、结算、未知用量、成本归因 |
| `trace` | 请求级 Trace、指标 |
| `eval` | 评测集回放、指标计算、报告 |
| `prompts` | Prompt 版本、门禁、灰度（后续） |
| `integrations` | 语义缓存、Guardrail、配额（可选） |

### 2.2 Java 业务服务

| 模块 | 职责 |
|---|---|
| `session` | 会话、消息、状态 |
| `intent` | 意图识别（规则 + 便宜模型） |
| `faq` | FAQ/文档检索、引用 |
| `ticket` | 工单抽取、校验、草稿、确认、状态流转 |
| `handoff` | 转人工状态 |
| `policy` | 低置信度/无法解决策略 |

### 2.3 前端

| 页面 | 内容 |
|---|---|
| 聊天页 | 消息流、流式回答、引用、工单卡片、转人工 |
| 网关面板 | 请求列表、Trace 详情、路由原因、成本、评测对比 |

## 3. 关键数据流

### 3.1 FAQ 回答

```text
用户消息
  -> Java: 意图 = faq_answer
  -> Java: FAQ 检索 top-k
  -> 网关: task=faq_answer, 证据摘要, 历史
  -> 路由: 便宜模型（默认）/ 强模型（证据不足/低置信度）
  -> 流式返回
  -> Java: 保存消息、Trace
```

### 3.2 工单抽取

```text
用户: “我要开票，订单 A123”
  -> Java: 意图 = ticket_create
  -> 网关: task=ticket_extract, schema, 用户消息
  -> 路由: 便宜模型；JSON 校验失败/缺字段 -> 强模型
  -> 返回结构化字段 + 置信度
  -> Java: 校验必填字段
     - 缺字段 -> CLARIFY（追问，不建单）
     - 完整 -> 创建 DRAFT 工单，等用户确认
```

### 3.3 低置信度 / 无法解决

```text
每轮结束计算 risk_score
  -> 显式触发（转人工/投诉/高风险）: 立即 HANDOFF
  -> 连续 2 轮低分 / 升级后仍无法解决: DRAFT_TICKET
  -> 缺信息: CLARIFY
  -> 否则: ANSWER
```

## 4. 状态模型

不要用单一扁平枚举。采用五个正交区域 + 决策表。

### 4.1 正交区域（MVP 最小集）

| 区域 | MVP 状态 | 说明 |
|---|---|---|
| Session | ACTIVE / WAITING_USER / WAITING_HUMAN / CLOSED | 会话阶段 |
| Turn | ANSWER / CLARIFY / ESCALATE / TICKET_DRAFT / HANDOFF / REFUSE | 单轮决策 |
| Ticket | NONE / DRAFT / CONFIRMED / CLOSED | 工单生命周期 |
| Handoff | NONE / REQUESTED / CONNECTED / ENDED | 转人工生命周期 |
| Stream | CONNECTING / STREAMING / COMPLETED / FAILED / CANCELLED | 网关流式请求 |

> 完整状态（QUEUED、ASSIGNED、REOPENED、TIMEOUT 等）在后续迭代补；MVP 不做无人消费的状态。

### 4.2 单轮决策表

| 条件 | 动作 | 后置状态 |
|---|---|---|
| 用户明确要求人工 / 高风险 | HANDOFF | Session -> WAITING_HUMAN |
| 缺必填槽位 | CLARIFY | Session -> WAITING_USER |
| 超范围 / 政策不允许 | REFUSE | Session -> CLOSED 或 WAITING_USER |
| 证据充分 + 校验通过 | ANSWER | Session -> ACTIVE / CLOSED |
| 证据不足但强模型可能解决 | ESCALATE_MODEL | Session -> ACTIVE |
| 连续 2 轮低置信度 / 升级后仍无法解决 | CREATE_TICKET_DRAFT | Ticket -> DRAFT；Session -> WAITING_CONFIRM |
| 上游瞬时错误 | RETRY / FALLBACK | Stream -> CONNECTING |
| 草稿待确认 | WAIT / CONFIRM | Session -> WAITING_CONFIRM |
| 人工已接入 | WAIT | Session -> HUMAN_ACTIVE |

### 4.3 评测标签（粗粒度）

`AI_RESOLVED` / `AI_CLARIFIED_RESOLVED` / `AI_ESCALATED_RESOLVED` / `TICKET_DRAFTED` / `HANDOFF` / `REFUSED` / `UNRESOLVED`。

副作用标签：`ticket_created`、`handoff_triggered`、`escalated_model`。

## 5. 数据模型（草案）

```text
sessions(id, user_id, status, created_at, updated_at)
messages(id, session_id, role, content, created_at)
tickets(id, session_id, status, fields_json, confidence, created_at, updated_at)
ticket_events(id, ticket_id, event_type, payload_json, created_at)
model_calls(id, request_id, attempt, provider, model, prompt_version,
            input_tokens, output_tokens, cost, currency,
            status, error_code, latency_ms, created_at)
request_traces(request_id, session_id, task, route_reason, fallback_path,
               final_model, cost, status, created_at)
eval_runs(id, dataset_version, prompt_version, policy_version, metrics_json, created_at)
eval_items(id, run_id, conversation_id, expected_label, actual_label, detail_json)
prompt_versions(id, name, version, content, status, created_at)
```

## 6. API

### 6.1 网关

- `POST /v1/chat/completions`：OpenAI 兼容，支持 `stream=true`。
  - M6-A 在 scope 校验后、幂等认领/预留和建立 SSE 前检查 `messages[].content`。命中返回 HTTP 422 和 `{"detail":"guardrail_payment_card"}`，零成本 Trace 落库成功时，响应头 `X-Request-ID` 可查同状态的记录。Trace 写入失败仍返回 422，不提供不可查询的请求 ID。Trace 元数据只保留截断且去除 NUL 的标识字段；未路由时 provider、model 为空，不记录消息内容。
- `GET /v1/traces/{request_id}`：Trace 详情。
- `GET /v1/models`：模型目录与健康状态。
- `POST /v1/eval/runs`：触发离线评测（内部/CLI 使用）。

请求扩展字段（放在 `metadata`）：

```json
{
  "metadata": {
    "session_id": "s_123",
    "task": "faq_answer",
    "prompt_version": "faq-answer@3",
    "budget_currency": "CNY",
    "budget_limit": 0.02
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
- `GET /api/tickets/{id}`
- `POST /api/tickets/{id}/confirm`
- `POST /api/tickets/{id}/cancel`
- `POST /api/sessions/{id}/handoff`

## 7. 路由、回退与成本

### 7.1 路由特征

- 任务类型：`faq_answer` / `ticket_extract` / `intent`
- 输入长度、是否多轮、是否含附件
- 检索证据分数、引用数量
- 输出校验结果、模型置信度
- 模型画像：质量、价格、P95、错误率、健康状态
- 预算：请求预算、租户预算

### 7.2 路由策略

- 静态基线：任务 -> 固定模型
- 成本优先：满足质量下限的最便宜模型
- 升级：低置信度/校验失败 -> 强模型
- 回退链：主模型 -> 备用 Provider -> 明确失败

### 7.3 流式语义（提交点）

- 在发送首个**文本或工具增量**前锁定本次尝试；此前且总时限内允许一次回退；
- 锁定后进入 `STREAMING`，再失败一律 `FAILED`，标记 `incomplete=true`，不拼接第二个模型；
- 正常结束发送终帧（`event: done` + `finish_reason`）；**缺少成功终帧视为断流**；
- 客户端断开：`CANCELLED`，逐跳取消上游、限时关闭连接，流终态只提交一次；
- 迟到 usage 不回改终态，进入账本对账。

### 7.4 成本账本

- 每次**出站前**事务划拨该次调用费用上界；重试/回退也必须逐次准入，不能击穿请求硬预算；
- 先持久化尝试与占额，再发请求；结算/释放与尝试状态同事务；
- 按 `attempt_id` 幂等：重复导入 usage 只扣一次；
- 未知 usage：继续占额并标记 `unknown`，后续凭供应商记录补结；
- 崩溃恢复：重启后按未结算尝试恢复，结果不明则挂账，不重复扣费；
- 并发争用：原子条件更新；余额不足则拒绝或降级，并记录原因。

### 7.5 Trace 与账单闭合

必须串联：`turn_id → request_id → attempt_id → provider_request_id`。  
每次尝试记录：模型/版本、Prompt 版本、usage 来源（provider/估算/未知）、价格版本、提交时间、终止原因（done/failed/cancelled/incomplete）。  
验收：一次回退的两次调用都能定位，已知费用可重算，未知占额可解释。

## 8. 评测架构

```text
eval/datasets/conversations/*.yaml
        |
        v
eval runner -> Java 业务服务 / 网关
        |
        v
结果 JSON -> scorer -> 报告（Markdown/HTML）
        |
        v
CI 门禁 / 人工复核
```

详见 `docs/02-evaluation.md`。

## 9. 开源组件集成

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

- **ADR-001**：网关用 Python FastAPI；业务服务用 Java Spring Boot；前端用 TS。
- **ADR-002**：不做纯网关，绑定智能客服业务；业务只是 workload，差异化在网关。
- **ADR-003**：MVP 差异化 A+B+C，D 支撑；E/F/G 后置。
- **ADR-004**：工单规则 B：普通对话不建单；明确业务办理建单；低置信度/无法解决建草稿工单。
- **ADR-005**：状态用正交区域 + 决策表；MVP 每区 3–5 态，不做无人消费的状态。
- **ADR-006**：Java 业务服务默认 Spring Boot + HTTP。LangChain4j 仅用于 FAQ 文档入库、chunking、embedding、pgvector 检索、可选 rerank；不使用其 `ChatLanguageModel` 直接调 LLM（避免绕过网关路由/成本/Trace），不使用 `ChatMemory` 与业务库消息双写，不承担 tool calling 编排。Spring AI / Spring AI Alibaba 不作为默认选择。
- **ADR-007**：tool calling 只做跨 Provider 归一化，不执行工具、不做沙箱。

## 12. 与现成网关的差异

| 方案 | 已覆盖 | 我们的差异 |
|---|---|---|
| LiteLLM | 统一接口、多 Provider、fallback、budget、semantic cache | 路由由评测集和门禁驱动；流式首 token/断流/取消语义可断言；成本账本按 attempt 对账 |
| APISIX / Envoy AI Gateway | 边缘限流、鉴权、可观测、部分模型路由 | 不做边缘网关，做应用侧 LLM 控制面；评测与 Prompt 门禁是核心 |
| 自研最小网关 | — | 只保留 2 家 Provider，把深度放在路由评测、流式失败和对账 |

面试时必须能回答：“为什么不用 LiteLLM？”  
答案：**LiteLLM 解决的是统一接入和通用路由；本项目解决的是特定客服任务上的质量-成本决策，以及可验证的流式失败与计费语义。** 用 LiteLLM 做基线对比，而不是假装它不存在。

## M7 FAQ 证据与来源

Java `FaqService` 从 classpath `faq/knowledge.tsv` 加载唯一 ID、版本、标题、关键词、正文，启动时检查格式和重复 ID。语料标明演示政策，不代表真实商家承诺。查询以 NFKC、小写、去空白归一化，按匹配关键词长度累加、ID 稳定排序，返回最多 3 条。这是可复跑的关键词基线，不宣称语义检索能力。

M8 将默认检索替换为下文的 Lucene 全文检索，M7 算法保留在 `keywordSearch`，仅用于同语料对照。

普通与流式先生成一次不可变 `FaqEvidence`，同一对象的 Prompt 提供给网关，资料快照用于响应的 `sources` 数组：`{id,title,version,content}`。这些资料是生成时提供的候选证据，并未验证模型逐句采用或忠实于资料。来源由业务服务生成，忽略 Provider 声称的来源字段。未命中返回空数组，并在 system Prompt 中要求说明缺少知识库依据、不得编造政策；前端显示缺少参考资料的提示。

`sources` 随既有 `turns.response_json` 原子保存，无新增迁移。普通 HTTP、SSE `done.response`、同轮幂等重放与会话 GET 的 assistant 消息均返回原快照；重放不检索新版本。流式中断不发送完整回答的来源卡片。前端每条完成回答可展开资料正文、ID、版本，展示名称为“参考资料”，不把候选资料称为事实核验。知识库只读取随应用发布的本地文件，本期没有上传入口、embedding API、向量库或额外外部调用。

## M8 FAQ 全文检索

`FaqService` 继续拥有语料与证据构造，基础设施层 `LuceneFaqIndex` 负责中文分词、索引与检索。Lucene 10.6.1 的 core、analysis-smartcn（传递引入 analysis-common）统一版本；不新增常驻搜索服务。启动时按来源 ID 排序，将标题、关键词和正文建入 `ByteBuffersDirectory`，关闭 writer 后共享不可变 reader/searcher。关闭服务时 `@PreDestroy` 释放资源，读写锁防止关闭与检索交错，关闭可重复执行。

查询先截取最多 4096 个 UTF-16 单位、NFKC 和小写归一化，使用 `SmartChineseAnalyzer` 与索引一致分词，剔除泛问词与非字母词项，最多 32 个不同词项。不解析用户查询语法。每个词项在标题、关键词、正文以 3:2:1 权重查询，各字段取最佳分并加 0.1 tie-break；词项间求和，至少匹配一半向上取整。BM25 使用 k1=1.2、b=0.75；返回 Top 3，同分以 ID 稳定排序。分数仅是相关性排序值，不是置信概率。

知识库从 4 条增加到 14 条：保留旧资料 ID/版本/正文，新增 10 条 `2026-12-demo-v2` 资料。资料由项目编写、标明“演示政策”，没有把模拟退款时效等描述当作外部权威政策。该索引不做语义扩展、指代消解或蕴含验证；正文词重合仍会误命中，最少词项覆盖可能漏掉长问句。未来升级须在固定标注集上比较召回与无关命中，不能用相关性分数阈值推导回答正确率。

## M9 无命中业务决策与结果恢复

在已有意图规则选择 ANSWER 后，业务层只检索一次，将同一份 `FaqEvidence` 用于共享的 `FaqEvidencePolicy` 和网关请求。无命中时第一次本地 CLARIFY，状态 WAITING_USER；若前一完成轮是 CLARIFY 且 decisionReason=faq_no_evidence，本次仍无命中则本地 HANDOFF，状态 WAITING_HUMAN。命中或其他业务动作自然打断连续判断；没有独立累计计数器。只检查是否为空，不把 BM25 分数当置信度。普通与流式使用相同纯决策函数。

`TurnService.claim` 在 session 行锁事务内认领轮次并读取前一已完成结果，结果写入 `TurnClaim.previousFaqMiss`。重放先返回持久化响应，不再检索或做决策。完成事务校验 hash、PROCESSING、claim token，保存 assistant、业务状态、handoff、审计和 response_json。自动转人工传 system actor，手动/明确用户请求传 user；任何写入失败整体回滚，再以原文认领重试。WAITING_HUMAN/CLOSED 拒绝新轮，已存在的完成轮仍可重放。

无命中不会进入网关，不产生 sources 或 gatewayRequestId，流式只发一帧成功 done.response。此时即便输入为卡号，也没有出站 Guardrail 422；本地历史继续受旧轮数字遮蔽策略保护。命中资料后需要出站时仍执行网关 Guardrail，覆盖卡号拒绝与同轮改文恢复。

响应增加可空 decisionReason，沿用 response_json 无需迁移。命中 ANSWER、业务追问和 HANDOFF 的原因在普通/流式初次响应与重放中一致。新增只读轮次接口返回 NOT_FOUND/PROCESSING/FAILED/COMPLETED，仅完成状态返回完整响应。前端断流/取消后先查询服务端终态，完成则恢复消息、来源、工单和转人工并推进轮次；未知则锁定输入/转人工，显示同步按钮；FAILED/NOT_FOUND 只允许原文重试。NOT_FOUND 可能与尚未提交的旧请求交错，因此不允许立即改文。

第一次本地追问在页面显示“等待补充信息”，自动转人工显示“等待人工接入”并禁用聊天。内部原因码不直接展示给客户。HTTP 断开可能发生在数据库提交后，所以客户端取消不等价于业务回滚；只读恢复用于收敛这种未知终态。

M9 恢复补充：轮次查询增加可空 failureCode，仅 FAILED 且已知 guardrail_payment_card 时返回该码，以恢复删除卡号后同轮发送的能力。PROCESSING/查询失败时提供“按原文重试”，复用原消息对；后端仍由活跃409或过期claim token接管决定是否执行。普通FAILED/NOT_FOUND保持原文约束，避免迟到提交与改文交错。

普通 Java 消息使用由会话 ID、轮次和业务幂等键派生的网关键，共用预算范围内的不同会话可以独立使用相同客户端键。原文重试依旧复用该轮对应的出站键。
