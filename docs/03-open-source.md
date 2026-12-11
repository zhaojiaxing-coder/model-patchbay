# 开源选型与集成 v0.1

> 原则：能用成熟组件就不自己造；但必须写清“组件解决什么、不解决什么、我们补什么”。
> 核实日期：2026-12-11。

## 1. 语义缓存（E）

### 首选：RedisVL `SemanticCache`

- License：MIT。
- 能力：向量检索、`distance_threshold`、TTL、`filterable_fields`、自定义 embedding。
- 适合：FAQ 等“问题相似且答案稳定”的场景。
- 不解决：答案过期判断、租户权限、业务事件失效、多轮上下文判定。
- 接入：Redis Search / Redis 8 + embedding + 索引初始化。

### 备选：LiteLLM 内置 `redis-semantic`

- License：MIT。
- 能力：多模型统一接口、Redis/Qdrant/Valkey 语义缓存、TTL、namespace、命中观测。
- 注意：官方提示语义缓存面向单轮请求；多轮/agent 流量可能重放过期回答。
- 适合：已经使用 LiteLLM 作为基线/运行时的场景。

### 不推荐作为首选

- GPTCache：可用，但发布节奏与租户隔离/失效需自行封装。
- LangChain `RedisSemanticCache`：若网关不用 LangChain，不建议为缓存引入整套 LangChain。
- Portkey / Helicone：更偏托管平台，增加外部依赖与数据驻留。

### 我们的封装边界

- `CachePolicy`：哪些任务允许缓存（FAQ 白名单）；
- `TenantScope`：缓存 key 含租户、模型、语言、知识库版本、Prompt 版本；
- `CacheInvalidation`：知识库/Prompt 变更时失效；
- 统计：命中率、误命中率、回源率、节省成本。

## 2. Guardrail（F）

### 运行时

| 组件 | License | 用途 | 边界 |
|---|---|---|---|
| NVIDIA NeMo Guardrails | Apache-2.0 | 客服范围、高风险流程、jailbreak 检测 | 规则/模型仍可能被绕过；中文效果需测试 |
| Microsoft Presidio | MIT | PII 识别/脱敏 | 中文需自定义 recognizer/正则/NER |
| Guardrails AI | Apache-2.0 | JSON/schema/字段范围/引用格式校验 | 不单独承担提示注入检测 |

### 测试/红队（放 CI，不做运行时拦截）

- Promptfoo（MIT）：prompt/模型/red-team 测试。
- Garak（Apache-2.0）：jailbreak、prompt injection、数据泄露扫描。

### 不推荐引入

- LLM Guard：仓库已归档（2026-07-09），新项目不要用。
- Rebuff：已归档（2025-05-16），只适合阅读思路。
- Llama Guard / Prompt Guard：License 为 Meta Llama Community License，不能当作 MIT/Apache 依赖。

### 我们的封装边界

- `SafetyDecision`：放行/脱敏/拒绝/转人工；
- 决策原因入 Trace；
- 离线红队集 + 中文误报/漏报指标；
- 不把 Guardrail 当成权限系统或数据库校验的替代品。

## 3. 多租户配额 / 公平调度（G）

> 调研进行中。初步候选：LiteLLM budget/rate limit、Apache APISIX AI Gateway、Envoy AI Gateway、Higress。
> 待确认：公平调度是否有现成实现，还是必须自写加权队列。

### 我们的边界（待定）

- MVP 不做多租户计费；
- 只保留最小 API Key + 请求预算；
- 后续如需配额，优先复用 LiteLLM 或 APISIX，不自己写令牌桶全家桶。

## 4. 集成策略

| 方向 | 策略 | 进入 MVP？ |
|---|---|---|
| 语义缓存 | RedisVL，FAQ 白名单，租户/版本过滤 | 否，后续 |
| PII | Presidio 中间件 | 否，后续 |
| 对话范围 | NeMo Guardrails 或轻量规则 | 否，后续 |
| 输出校验 | Guardrails AI 或自写 JSON schema | 是（工单抽取必须） |
| 红队测试 | Promptfoo/Garak | 是（CI 可选） |
| 配额/限流 | 待 G 调研 | 否，后续 |

## 5. 面试叙事

不要说“我集成了 RedisVL/NeMo/Presidio”，要说：

> “语义缓存不是相似就复用，而是经过租户过滤、任务白名单、阈值、TTL、知识库版本和回源策略后的决策；Guardrail 也不能替代权限和数据库校验。我用离线红队集和误命中率证明这些边界是否成立。”

这样体现的是选型、约束、集成、验证和运营，而不是拼装。
