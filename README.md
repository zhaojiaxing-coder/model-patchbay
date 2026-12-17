# Model Patchbay

[Go 源码](services/gateway/online/) · [从一次请求学 Go 网关](docs/go-gateway.md#从一次请求学-go-网关) · [启动、评测与回退](docs/go-gateway.md) · [后端代码结构与依赖约束](docs/15-code-structure.md)

**模型配线板** — 面向智能客服的评测驱动 LLM 网关：**评测驱动路由、流式故障降级、调用成本对账**。

> *A patchbay routes any signal to any device; Model Patchbay routes any request to the right model.*

> 当前实现覆盖 M1–M5、M6-A 银行卡号出站检查、M7–M9 FAQ 检索、来源快照与无资料恢复。阅读后端从 [代码架构与源码导航](docs/01-architecture.md) 开始。验收范围见 [需求规格](docs/00-requirements.md)。

## 为什么做这个

智能客服不是“接一个大模型 API”就能上线：

- 简单 FAQ 和复杂工单应该走不同模型，否则成本失控；
- 流式回答在首 token 前失败可以回退，已经输出一半再断流不能偷偷换模型；
- 一次请求可能重试、回退多次，成本必须能对账；
- AI 连续答不好时，应该创建草稿工单或转人工，而不是无限追问。

这个项目把这些问题收进一个 **LLM 网关**，用智能客服作为业务载体。

## 当前架构

```text
TS 前端（聊天页 + 网关面板）
        |
Java 业务服务（会话、Lucene FAQ、工单、无资料追问和转人工）
        |
Go 网关（路由、流式、回退、成本、Trace）
        |
Provider A（便宜） / Provider B（强）
```

## 目标架构（设计方案）

在[八项迭代路线图](docs/00-requirements.md#12-后续迭代路线图)查看当前状态和验收记录。每项的实施顺序、故障演练和交付标准见[八项实施与验收计划](docs/16-iteration-plan.md)。

本地链路支持 CLI 和异步任务两种入口。桌面网页只访问 Java，模型生成统一通过 Go 网关。启动命令、验收边界与报告见[本地验收](docs/evidence/README.md)。[故障记录](docs/evidence/faults.md)覆盖队列重投和索引续建。

### 系统全景与可观测性

```mermaid
flowchart LR
    UI[React 桌面网页] --> BIZ[Java 业务服务]
    BIZ --> BDB[(业务 PostgreSQL / pgvector)]
    BIZ -->|HTTP / SSE| GW[Go 网关]
    GW --> LDB[(账本 PostgreSQL)]
    GW -->|限流与熔断| R[(Redis)]
    GW --> P[Provider]
    BIZ -.-> OTEL[OpenTelemetry Collector]
    GW -.-> OTEL
    EW[评测 Worker] -.-> OTEL
    OTEL -.-> TEMPO[Tempo]
    PROM[Prometheus] -.抓取.-> BIZ
    PROM -.抓取.-> GW
    PROM -.抓取.-> MQ[RabbitMQ]
    PROM -.抓取.-> EXP[PostgreSQL Exporter]
    GRAF[Grafana] -.查询.-> PROM
    GRAF -.查询.-> TEMPO
```

### RabbitMQ 任务分发与故障处理

```mermaid
flowchart LR
    API[Java 任务与索引 API] -->|同一事务| DB[(业务状态和 Outbox)]
    DB --> RELAY[Java Relay]
    RELAY -->|确认发布| MQ[RabbitMQ]
    MQ --> Q1[评测队列]
    MQ --> Q2[索引队列]
    Q1 --> EW[Python 评测 Worker]
    Q2 --> KW[Java 索引 Worker]
    EW -->|领取与进度| API
    EW -->|网关对照| EVAL[独立 Go 评测网关]
    EW -->|业务回放| CHAT[Java 会话 API]
    CHAT --> GW[网关 HTTP API]
    GW --> LEDGER[(账本)]
    EVAL --> EDB[(隔离评测账本)]
    KW --> DB
    RELAY -->|重试耗尽事件| DLQ[独立死信队列]
    Q1 -.坏消息.-> DLQ
    Q2 -.坏消息.-> DLQ
```

评测和知识库构建分别使用自己的队列、令牌和处理进度。允许重复投递，按数据库代次和运行身份约束副作用。用量未知时保留预算，缺少计费证据的请求须先对账。详情见[故障窗口](docs/16-iteration-plan.md#23-状态与故障窗口)。

## 现有能力与评测目标

- **路由与评测**　在线按任务静态路由，离线评测可对照固定档位与规则策略。现有样本用于探索，生产质量与成本收益仍待验证。
- **流式故障语义**　首 token 前可回退；半途断流显式标记不完整；客户端取消传导到上游。
- **调用成本对账**　预算预留、结算、异常用量、按请求归因。
- **Prompt 版本**　Trace 记录版本。完整的评测门禁仍是设计目标。

## 文档

- [需求规格](docs/00-requirements.md)
- [架构设计](docs/01-architecture.md)
- [评测方案](docs/02-evaluation.md)
- [开源选型与集成](docs/03-open-source.md)
- [面试讲述与简历表达](docs/04-interview.md)
- [工程规范](docs/05-engineering-standards.md)
- [Review 流程](docs/06-review-workflow.md)
- [M1 Review 记录](docs/07-m1-review.md)
- [M2 流式架构调研](docs/08-m2-streaming.md)
- [M2 Review 记录](docs/09-m2-review.md)
- [M3 评测骨架](services/gateway/eval/README.md)
- [M5 前端与流式契约](docs/10-m5-frontend.md)
- [M7 FAQ 来源快照](docs/11-m7-faq-evidence.md)
- [M8 全文检索](docs/13-m8-fulltext.md)
- [M9 无证据决策和恢复](docs/14-m9-evidence-policy.md)
- [前端 README](frontend/README.md)
- [AGENTS.md](AGENTS.md)
- [CONTRIBUTING.md](CONTRIBUTING.md)

## 非目标

- 不做完整坐席工作台
- 不做多租户计费
- 不做 10 家 Provider
- MVP 不做工具执行沙箱
- 不在 MVP 引入语义缓存 / Guardrail / 多租户公平调度，后续按开源组件接入

## License

MIT
