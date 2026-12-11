# Model Patchbay

**模型配线板** — 面向智能客服的评测驱动 LLM 网关：**评测驱动路由、流式故障降级、调用成本对账**。

> *A patchbay routes any signal to any device; Model Patchbay routes any request to the right model.*

> 状态：M1–M5 已实现（网关、SSE、评测骨架、Java 业务服务、React 前端 + 网关面板）；M6 为可选项。范围以 `docs/00-requirements.md` 为准。

## 为什么做这个

智能客服不是“接一个大模型 API”就能上线：

- 简单 FAQ 和复杂工单应该走不同模型，否则成本失控；
- 流式回答在首 token 前失败可以回退，已经输出一半再断流不能偷偷换模型；
- 一次请求可能重试、回退多次，成本必须能对账；
- AI 连续答不好时，应该创建草稿工单或转人工，而不是无限追问。

这个项目把这些问题收进一个 **LLM 网关**，用智能客服作为业务载体。

## 架构

```text
TS 前端（聊天页 + 网关面板）
        |
Java 业务服务（会话、FAQ、工单、低置信度策略）
        |
Python FastAPI 网关（路由、流式、回退、成本、Trace、评测）
        |
Provider A（便宜） / Provider B（强）
```

## 核心差异化

- **A. 评测驱动路由**：用真实+主流客服场景的分层对话集（初始估计约 80 段，按覆盖与统计功效定），对比全便宜、全强、规则路由，输出成本-质量帕累托。
- **B. 流式故障语义**：首 token 前可回退；半途断流显式标记不完整；客户端取消传导到上游。
- **C. 调用成本对账**：预算预留、结算、异常用量、按请求归因。
- **D. Prompt 版本 + 评测门禁**：Prompt 变更必须过评测，支撑 A 的闭环。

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
