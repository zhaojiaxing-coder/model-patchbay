# 工程规范 v1.0

> 在线网关迁移至 Go，Java 业务服务不变。Python 保留评测、旧版对照和回退入口。以 [Go 网关契约](go-gateway.md) 为准。

> 目标：把“能跑”约束成“可验证、可维护、可审计”。与 `AGENTS.md` 配套。

## 1. Python 网关

### 结构与类型

- Python 3.12；所有公共函数/方法有类型标注。
- FastAPI 边界用 Pydantic 模型；内部对象用 dataclass。
- 运行模块按 `admission`、`routing`、`execution`、`ledger`、`providers` 划分。评测独立放在 `eval`，详见[后端代码结构](15-code-structure.md)。
- 不在 `main.py` 里堆业务逻辑；请求生命周期由 execution 管理。

### 异步与阻塞

- 异步端点中禁止直接执行阻塞 DB/文件 IO。
- 同步 DB 方法用 `run_in_threadpool` 调用。
- Provider 调用统一 `httpx.AsyncClient`，显式超时。
- 客户端断开必须取消上游；不得让协程在后台继续跑。

### 金额与账本

- 金额只用整数微单位（micros）；禁止 float。
- 先 reserve 再出站；重试/回退逐次 reserve。
- `spent + reserved <= limit` 是硬不变量。
- `actual > reserved` 时：spent 只加 reserved，超出记 `overage_micros`。
- 未知 usage 保留预留，标记 UNKNOWN，等待对账。
- 锁顺序：budget 行 → attempt 行；不要反向。
- 所有状态转移有明确前置状态；重复结算幂等。

### 错误处理

- Provider 适配器把 HTTP 错误、非法 JSON、缺字段、缺 usage 归一化。
- 主流程必须处理：释放/标记预留、写 Trace、失败幂等键。
- API 错误码：
  - 400：参数非法 / 币种不匹配
  - 402：预算不足
  - 404：scope / Trace 不存在
  - 409：幂等键正在处理
  - 502：上游 Provider 错误
  - 500：未预期内部错误

### 日志与 Trace

- Trace 记录 request_id、attempt_id、provider、model、usage 来源、价格版本、latency、状态、fallback 路径。
- 不记录完整 prompt / 用户隐私；需要时脱敏。
- 日志结构化；不要用 print。

### 测试

- 每个 bug fix 有回归测试。
- 并发测试使用 barrier；断言预算不变量。
- 测试 scope 唯一；结束清理。
- 不调用真实 Provider；用 FakeProvider / CaptureProvider。
- 测试不得依赖执行顺序。

## 2. Java 业务服务

- Java 21 + Spring Boot；普通 Service/Repository，不引入 AI 编排框架。
- 通过 HTTP/SSE 调用网关；超时、重试、幂等键显式配置。
- LangChain4j 仅用于 FAQ 文档入库、chunking、embedding、pgvector 检索、可选 rerank。
- 不使用 LangChain4j `ChatLanguageModel` / `ChatMemory` / tool calling 编排。
- 工单状态机、幂等键、审计日志优先。
- 公共接口/数据结构变更要同步文档。

## 3. 前端

- React + TypeScript + Vite。
- 不把 Provider key 放前端；不直接调 Provider。
- 流式消费处理 `incomplete`、断流、取消。
- 页面范围：聊天页 + 一页网关面板；不做完整管理后台。

## 4. 数据与迁移

- PostgreSQL 16；所有金额字段用 BIGINT micros。
- 账本表加非负 CHECK；状态字段有合法值约束。
- 迁移脚本进仓库；不要手改生产库。
- 测试数据用唯一 scope，结束清理。

## 5. 可观测性

- 请求级 Trace：路由原因、模型、token、成本、延迟、fallback、错误码。
- 指标：QPS、错误率、P95、成本/请求、缓存命中率（后续）、fallback 率。
- 告警：预算异常、未知用量积压、Provider 错误率、连接池耗尽。

## 6. 安全

- 密钥只放环境变量；不进仓库、日志、Trace。
- 输入边界校验；不信任客户端 metadata。
- 不执行不可信代码；工具沙箱不在当前范围。
- 不删除真实数据；测试数据可清理。

## 7. Definition of Done

- 需求/架构文档已更新；
- 代码通过 `pytest` + `ruff`；
- P0/P1 行为有回归测试；
- 账本不变量有断言；
- 失败路径有 Trace 和预留处理；
- 没有绕过网关的 LLM 调用；
- 提交信息说明原问题与影响。
