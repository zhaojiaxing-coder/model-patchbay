# Model Patchbay 开源选型与集成 v1.0

> 原则：能用成熟组件就不自己造；但必须写清“组件解决什么、不解决什么、我们补什么”。
> 框架/库的具体版本不作为设计约束；遇到兼容问题再替换。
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

**结论：本期不接入，不再做框架级调研。**

- MVP 不做多租户计费；
- 只保留最小 API Key + 请求预算；
- 后续如需配额，优先复用 LiteLLM 的 budget/rate limit 或 APISIX/Envoy 的限流插件；
- 公平调度（加权队列）没有明显现成方案，真要做得自己写，但不进入当前范围。

### 为什么后置

个人项目没有真实租户，模拟出来的“公平”很难让面试官信服；投入产出低于路由评测、流式语义和成本对账。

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

## 6. 与 LiteLLM / APISIX / Envoy 的对比

| 方案 | 已覆盖 | 不覆盖 / 我们的差异 |
|---|---|---|
| LiteLLM | 统一接口、多 Provider、fallback、budget、spend tracking、semantic cache | 路由是静态权重/成本规则；不做特定任务上的评测门禁；流式首 token/断流/取消语义与按 attempt 对账不是核心 |
| APISIX / Envoy AI Gateway | 边缘鉴权、限流、可观测、部分模型路由 | 边缘网关不是应用侧 LLM 控制面；不做评测集/ Prompt 门禁/业务级路由实验 |
| 自研最小网关 | 2 家 Provider、路由、流式、账本、Trace | 只做窄而深：评测驱动路由 + 可断言的流式失败 + 可对账成本 |

**面试回答**：  
“LiteLLM 解决统一接入和通用路由，我用它做基线对比；本项目解决的是特定客服任务上的质量-成本决策，以及可验证的流式失败与计费语义。差异不在‘支持多少家模型’，而在‘路由决策有没有评测依据、失败语义能不能断言、成本能不能对账’。”

## 7. Java 框架默认策略

- **默认**：Spring Boot + HTTP Client，业务服务不直接调用 Provider，也不重复网关的 LLM 编排。
- **按需引入**：FAQ 需要 Java 侧文档入库、chunking、embedding、pgvector 检索、可选 rerank 时，引入 LangChain4j；不使用其 `ChatLanguageModel`、`ChatMemory`、tool calling 编排。
- **场景限定**：Spring AI Alibaba 只在阿里云/DashScope 部署、需要 Nacos/Higress 等生态时考虑。
- **版本不是约束**：先定接口和边界，遇到兼容问题再替换；不在设计阶段锁死版本号。

