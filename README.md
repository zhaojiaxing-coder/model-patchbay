# Model Patchbay

[后端代码结构与依赖约束](docs/15-code-structure.md)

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
Python FastAPI 网关（路由、流式、回退、成本、Trace、评测）
        |
Provider A（便宜） / Provider B（强）
```

## 目标架构（设计方案）

在[八项迭代路线图](docs/00-requirements.md#12-后续迭代路线图)查看当前状态和验收记录。每项的实施顺序、故障演练和交付标准见[八项实施与验收计划](docs/16-iteration-plan.md)。

以下两图展示计划中的扩展。当前评测通过 CLI 运行，Redis、RabbitMQ、Outbox、独立 Worker 和图中的遥测链路尚未接入。现有调用流程见[运行架构](docs/01-architecture.md)。

### 系统全景与可观测性

聊天请求和 SSE 响应沿原有 HTTP 连接传输。两个服务各自把待发布事件与本地状态写入同一笔 PostgreSQL 事务，提交后由 Relay 投递。虚线表示遥测数据。

```mermaid
flowchart LR
    UI[React 前端] --> BIZ[Java 业务服务]
    BIZ --> BDB[(业务 PostgreSQL)]
    BIZ -->|可选 FAQ 缓存| R[(Redis)]
    BIZ -->|HTTP / SSE| GW[Python LLM Gateway]

    GW --> LDB[(账本 PostgreSQL)]
    GW -->|限流与健康状态| R
    GW --> P1[Provider A]
    GW --> P2[Provider B]

    BDB --> BO[Business Outbox]
    LDB --> GO[Gateway Outbox]
    BO --> PUB1[业务 Outbox Relay]
    GO --> PUB2[账本 Outbox Relay]
    PUB1 --> MQ[RabbitMQ]
    PUB2 --> MQ

    MQ --> EW[Evaluation Worker]
    MQ --> RW[Reconciliation Worker]
    MQ --> AW[Analytics Worker]

    BIZ -.-> OTEL[OpenTelemetry Collector]
    GW -.-> OTEL
    EW -.-> OTEL
    RW -.-> OTEL
    AW -.-> OTEL
    OTEL -.指标.-> PROM[Prometheus]
    OTEL -.追踪.-> TEMPO[Tempo]
    PROM -.-> GRAF[Grafana]
    TEMPO -.-> GRAF
```

### RabbitMQ 任务分发与故障处理

两个评测 Worker 竞争消费同一队列。网关评测直接调用网关，业务回放通过 Java 会话接口逐轮执行。对账 Worker 通过网关账本核实费用，未知用量在取得计费证据前继续占用预留。

```mermaid
flowchart TB
    UI["React 前端"]

    subgraph JAVA["Java · Spring Boot"]
        BIZ["客服业务服务"]
        JOB["评测任务管理"]
        RELAY1["业务 Outbox Relay"]
    end

    subgraph PYTHON["Python · FastAPI"]
        GW["LLM Gateway"]
        ROUTE["模型路由"]
        LEDGER["成本账本"]
        RELAY2["账本 Outbox Relay"]
    end

    subgraph MQ["RabbitMQ"]
        EX["Topic Exchange"]
        Q1["评测任务队列"]
        Q2["对账任务队列"]
        Q3["统计事件队列"]
        DLQ["死信队列"]
    end

    subgraph WORKERS["独立 Python Worker"]
        EW1["Evaluation Worker 1"]
        EW2["Evaluation Worker 2"]
        RW["Reconciliation Worker"]
        AW["Analytics Worker"]
    end

    DB1[("业务 PostgreSQL")]
    DB2[("账本 PostgreSQL")]
    R[("Redis")]
    MODEL["模型 Provider"]

    UI --> BIZ
    UI --> JOB
    BIZ --> DB1
    JOB --> DB1
    BIZ --> GW
    GW --> ROUTE
    ROUTE --> R
    ROUTE --> LEDGER
    LEDGER --> DB2
    GW -->|逐次预留成功后| MODEL

    DB1 --> RELAY1
    DB2 --> RELAY2
    RELAY1 --> EX
    RELAY2 --> EX
    EX --> Q1
    EX --> Q2
    EX --> Q3

    Q1 --> EW1
    Q1 --> EW2
    Q2 --> RW
    Q3 --> AW
    EW1 --> GW
    EW2 --> GW
    RW --> LEDGER

    Q1 -.重试耗尽.-> DLQ
    Q2 -.重试耗尽.-> DLQ
    Q3 -.重试耗尽.-> DLQ
```

评测任务允许重复投递。重试时需复用同一次运行的会话、预算范围与逐轮幂等键，保存进度后再确认消息。图中仅画出网关评测的调用路径。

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
