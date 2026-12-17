# 后端代码结构与依赖约束

> Java 业务服务通过 HTTP 和 SSE 调用 Go 在线网关。Python 负责离线评测，并保留参考网关用于协议对照和回退。功能契约见 [需求](00-requirements.md)，执行时序见 [架构](01-architecture.md)。

## 1. 按修改原因找代码

同一业务的接口、规则和持久化放在同一模块内。只有一两个类的包也可以保留，只要对外职责明确。先看调用者需要知道什么，再决定是否增加接口。目录不设文件数配额。

### Go 在线网关

入口在 [online/main.go](../services/gateway/online/main.go)，HTTP 请求由 [chat.go](../services/gateway/online/chat.go) 协调。用 [一次请求的四个练习](go-gateway.md#从一次请求学-go-网关) 跟踪正常回复、回退和取消。

| 修改目标 | 位置 | 需要保持的行为 |
|---|---|---|
| 改策略或单价 | [internal/routing](../services/gateway/online/internal/routing/) | 同一输入可以脱离网络和数据库复算选档与费用。只在评测模式接受策略覆盖 |
| 改上游报文解析 | [internal/provider](../services/gateway/online/internal/provider/) | 解析文本、工具增量和用量。将事件交给调用者，避免在适配器里自行重试或结算 |
| 改请求执行顺序 | [chat.go](../services/gateway/online/chat.go)、[control.go](../services/gateway/online/control.go) | 出站前预留并检查许可，回退时重新走一遍。首个可见增量后不能更换模型 |
| 改事务与恢复 | [internal/ledger](../services/gateway/online/internal/ledger/) | 锁预算再锁尝试。重复结算只扣一次，活跃实例的预留不能被其他实例回收 |

### Java

包根为 `com.modelpatchbay.business`。会话和轮次共用行锁与事务，先合在 conversation 中，避免为跨包调用公开认领令牌和内部计划。

```text
business/
  BusinessApplication.java           Spring 启动与扫描根
  config/                            装配
  web/                               健康检查和异常映射
  shared/                            ID、时钟、请求摘要、审计主体、业务异常
    web/                             通用响应封装与成功码
  conversation/
    web/                             会话 HTTP 入口
    contract/                        消息、轮次、手动转人工输入输出
    application/                     工作流、普通及流式执行、认领与完成事务
    model/                           会话、轮次与消息状态
    persistence/                     会话、轮次、消息 Mapper
  intent/                            意图规则、动作、任务与必填字段
  faq/                               检索入口、来源、证据规则
    model/                           条目、命中、来源与证据规则
    search/                          检索策略、关键词基线与 Lucene 实现
  ticket/
    web/                             工单 HTTP 入口
    contract/                        确认、取消、工单视图
    application/                     事务、字段校验、审计与重放
    model/                           字段、提取及状态
    persistence/                     工单与审计 Mapper
  evaluation/                        任务提交、租约、报告与事件投递
  handoff/                           转人工事务、记录、事件和 Mapper
  gateway/                           Python 网关客户端契约、异常与配置
    dto/                             上游协议
    http/                            普通请求适配
    stream/                          流句柄、增量解析、JDK 适配
    web/                             Trace 查询代理
```

- **依赖方向**。conversation 可调用 intent、faq、ticket、handoff、gateway。ticket 与 faq 可依赖 intent 的稳定类型。gateway、handoff、intent 不回调 conversation。shared 不依赖任何业务模块。Web 层可依赖应用入口和契约，内部代码不依赖 Controller。不同业务不直接引用对方的 Mapper。配置负责装配。
- **抽象层次**。业务入口以 Service 接口公开，ServiceImpl 与接口同包，保留包内协作类的可见性，调用方按接口注入。事务注解放在实现上，认领和完成分两次提交。内部策略与工作流按职责命名。检索有关键词和 Lucene 两种算法，通过 FaqRetriever 对照，复用同一语料和证据构造。普通网关与 SSE 分别暴露窄接口，HTTP/JDK 处理协议细节。网关客户端不接收轮次实体，历史拼装留在调用方。固定状态与事件由枚举表达，对外值保持兼容。Java 数据对象用 Lombok，禁止声明 record。同一契约下的小类型按用途聚合。
- **数据边界**。已有快照字段保持原名，Web 与应用可共享稳定输入输出。现有 MyBatis 映射实体可保留注解；不为搬包另造一套等价实体。业务动作、数据库状态、报文字符串分别在对应边界转换。

### Python 参考网关与评测

参考实现位于 `services/gateway/app`。评测 CLI 和 Worker 通过 [remote.py](../services/gateway/eval/remote.py) 访问独立的 Go 实例。

```text
app/
  main.py                            依赖装配、HTTP 响应与错误映射
  config.py  enums.py  schemas.py     配置、协议值、共享模型
  admission/                         参数校验、scope 和卡号检查
  routing/                           静态路由、价格、调用计划
  execution/                         普通请求生命周期
    outbound.py                      两种协议共用的预留和出站许可
    streaming/                       事件状态机、帧编码、结算与可取消 I/O
  ledger/                            事务入口、DDL、幂等、Trace 与金额
  providers/                         Provider 协议、模拟和上游适配
eval/                                离线网关与真实 Java 业务回放
```

执行器调用路由、账本与 Provider。准入可读取账本并记录拦截。路由只能计算计划。账本不导入执行器、HTTP 路由或 Provider。运行代码不导入评测。两种调用各自管理终态，使用相同的费用计划和逐次预算准入。SQL 辅助函数接受调用方连接，不另开事务。

## 2. 按业务入口追踪请求

从 [会话接口](../services/business/src/main/java/com/modelpatchbay/business/conversation/web/SessionController.java) 的 `send` 或 `stream` 开始。普通响应和 SSE 分别进入 `MessageServiceImpl` 与 `StreamingMessageServiceImpl`。两者共用 [MessageWorkflow](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/MessageWorkflow.java) 的认领与决策逻辑。HTTP 调用和检索位于两笔事务之间。

| 现场或改动 | 沿调用链查到的规则 | 回归入口 |
|---|---|---|
| 用户补充问题后直接转人工 | [IntentPolicy](../services/business/src/main/java/com/modelpatchbay/business/intent/IntentPolicy.java) 先判意图。[FaqEvidencePolicy.decide](../services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEvidencePolicy.java) 只处理回答候选。前轮未命中来自已提交快照，排序单独看 [HybridFaqRanking](../services/business/src/main/java/com/modelpatchbay/business/faq/HybridFaqRanking.java) | [纯规则](../services/business/src/test/java/com/modelpatchbay/business/faq/FaqRulesTest.java) 和 [双协议](../services/business/src/test/java/com/modelpatchbay/business/conversation/FaqEvidenceHttpTest.java) |
| 已有回复却重复发送 | 用 sessionId、turnId 查 [TurnClaimHandler](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnClaimHandler.java)。已完成直接重放，只有符合修正条件的旧轮次能换内容。不要从当前会话状态反推历史回复 | [重放](../services/business/src/test/java/com/modelpatchbay/business/conversation/MessageReplayHttpTest.java) 和 [修正](../services/business/src/test/java/com/modelpatchbay/business/conversation/GuardrailRecoveryTest.java) |
| SSE 断流或取消 | [上游](../services/gateway/online/internal/provider/) → [流式写入](../services/gateway/online/stream.go) → [回退与结算](../services/gateway/online/chat.go) → [尝试记录](../services/gateway/online/internal/ledger/attempt.go)。按 request_id 查 Trace 和 attempt_no。Java 的 [StreamLifecycle](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/StreamLifecycle.java) 决定谁能提交或标记失败 | [Go 流式与取消](../services/gateway/online/gateway_test.go)、[Java 竞态](../services/business/src/test/java/com/modelpatchbay/business/conversation/StreamingMessageServiceTest.java) |
| 评测任务卡住或重试 | [提交入口](../services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationController.java) → [任务提交](../services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationServiceImpl.java)。用 jobId 和 generation 区分 [事件重投](../services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationOutboxRelay.java) 与 [任务重试](../services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationLeaseServiceImpl.java) 的 retryOrFail。报告聚合在 [EvaluationResultWriter](../services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationResultWriter.java) | [领取、接管与回滚](../services/business/src/test/java/com/modelpatchbay/business/evaluation/EvaluationJobTest.java) 和 [Worker 报文](../services/business/src/test/java/com/modelpatchbay/business/evaluation/EvaluationWorkerContractTest.java) |

[Go 评测版本](../services/gateway/online/evaluation.go) 包含路由和上游等运行源码的摘要。移动文件后需重新生成评测清单，使用新的 run ID。

Python 参考网关的适配器遵循 [Provider 协议](../services/gateway/app/providers/base.py)，在 `build_providers` 装配。路由只生成计划，预留与出站许可共用 [reserve_and_acquire](../services/gateway/app/execution/outbound.py)。评测目录和路由源码参与 [冻结目录摘要](../services/gateway/eval/catalog.py)，修改这些文件需要评估在途任务的重放兼容性。

### 兼容性验收

1. 先用集成测试核对手动转人工带已有工单时的重放快照、普通消息与显式转人工的操作身份。保留旧消息、旧摘要与同轮银行卡号修正资格，避免重发旧模型请求。通用消息的 ticketCount 口径不随搬包改变。
2. Java 按模块迁移并同步测试、扫描、包可见性和字符串引用。保留认领与完成两笔事务，检索及 HTTP 在事务外。校验 Spring 启动、MyBatis 注册、审计、并发接管、FAQ 排序与索引关闭。
3. Python 按职责移动模块，核对公开入口、相对导入、评测、故障注入和启动恢复。保留预留顺序、费用整数单位、未知用量挂账、幂等快照和 SSE 首段提交点。
4. 用自动化测试检查模块依赖、循环、Web 与 Mapper 隔离、Lucene 归属和 Python 离线边界。用违反规则的反例验证检查本身。运行独立 PostgreSQL 上的 Maven、pytest、Ruff 与前端契约回归，检查文档链接和本次改动范围。

## 3. 评审记录

独立评审与实施方一致同意上述划分，并采用以下兼容措施。

- 轮次计划、历史拼装、网关请求构造和认领实现同属 `conversation.application`，保持计划和令牌的内部访问范围。TicketFieldPolicy 和 TicketAudit 随 TicketService 归入 `ticket.application`，无需为换目录扩大可见性。
- 只有专用手动转人工接口在完成事务内保存累计工单数。普通消息仍返回本轮关联工单数，会话查询仍累计计数。旧快照原样重放，无法从历史 0 还原当时的总量。
- 新轮次摘要区分版本与操作，普通和流式属于同一种消息操作。识别老记录时同时校验旧摘要和原始用户消息。保持旧记录、认领令牌和原键的重试语义，不根据 HANDOFF 动作猜测调用入口。
- 路由可引用 Provider 协议来构造计划，只有执行器可以发起调用。账本操作和幂等更新沿用调用者事务。

参考 [Spring Modulith 的业务模块](https://github.com/spring-projects/spring-modulith/tree/9115f1d89ff292f97c2d5db7f771d3611af9834b/spring-modulith-examples/spring-modulith-example-full/src/main/java/example/order) 与 [模块结构测试](https://github.com/spring-projects/spring-modulith/blob/9115f1d89ff292f97c2d5db7f771d3611af9834b/spring-modulith-examples/spring-modulith-example-full/src/test/java/example/ModularityTests.java)，以及 [LiteLLM 的供应商协议适配](https://github.com/BerriAI/litellm/blob/ed0f2fefce9a948341d1ddd634dfdc6378e0c19f/litellm/llms/base_llm/chat/transformation.py)。


## 4. 修改时如何验证

Go 单元测试运行 `make gateway-go-unit`，完整 Go 测试另用 `make gateway-go-test`，见[验证入口](go-gateway.md#验证入口)。

Java 与 Python 测试从仓库根目录运行 `make backend-test`。预先设置独立的 `BUSINESS_TEST_DB_URL`、`KB_TEST_URL`（支持 pgvector）、`GATEWAY_TEST_DATABASE_URL` 和 `OUTBOUND_TEST_REDIS_URL`。使用隔离的测试库，保持真实 Provider 和消息投递关闭。该命令并发执行 Maven 和 pytest，任一失败都会返回非零。Java 最多同时运行两个测试类，同类方法串行，共用模拟网关的类使用资源锁。单独执行 `mvn test` 或 `make gateway-test` 时，缺少集成环境变量可能导致跳过。静态检查运行 `make gateway-lint`。


- [Java 结构测试](../services/business/src/test/java/com/modelpatchbay/business/ArchitectureTest.java) 随 Maven 运行。用 JDK 自带的 jdeps 读取编译后的类引用，按包检查循环和业务依赖，检查 Service 接口和对应实现、禁止 Java record 声明、Controller 直连 JDBC、跨业务引用 Mapper、Web 直连持久化和检索包外使用 Lucene。反射与配置字符串仍需启动测试覆盖。
- [Python 结构测试](../services/gateway/tests/test_architecture.py) 随 pytest 运行。解析静态导入，包括相对导入，检查顶层模块的依赖方向与环，禁止 app 引入 eval。动态导入不在检查范围内。
- 修改 Python 参考网关的路由时先看 [AttemptPlanner](../services/gateway/app/routing/attempts.py)。改流式提交点看 [StreamLifecycle](../services/gateway/app/execution/streaming/lifecycle.py)。改事务看 [Ledger](../services/gateway/app/ledger/store.py)，避免在 SQL 辅助模块提交事务。
- 修改同轮重放时联读 [TurnIdentity](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnIdentity.java)、[TurnClaimHandler](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnClaimHandler.java) 和 [TurnTransactionService](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnTransactionService.java)。测试入口和独立数据库参数见 [Java](../services/business/README.md) 与 [网关](../services/gateway/README.md)。

网关入口和执行器可以依赖 resilience 与 telemetry，账本只使用 telemetry 计时。两者都不能反向依赖执行器。业务库的任务、领取、报告、Outbox 与受控 Worker 入口在 evaluation 包内。
