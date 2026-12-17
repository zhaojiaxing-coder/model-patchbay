# 业务回放与网关对照

业务回放通过 Java HTTP API 观测真实动作。网关对照通过 HTTP 调用[独立 Go 实例](../../../docs/go-gateway.md)，运行前设置 GATEWAY_EVAL_TOKEN 和 EVAL_GATEWAY_URL。两者复用样本格式与评分函数。

**80 只是初始估计，不是目标。** 数据集按真实+主流客服场景覆盖决定；当前 seed 只有 22 段，结论一律视为探索性。

## 数据来源

| 来源 | 类型 | License | 说明 |
|---|---|---|---|
| CrossWOZ | crowd_task | 数据 CC-BY-4.0；代码 Apache-2.0 | 中文多轮任务型对话；10 段 seed，保留原始 ID、论文、数据哈希；标签来自原始 dialog_act |
| public FAQ paraphrase | faq_rewrite | project-authored paraphrase | 基于公开 FAQ 的人工改写，不复制原文，不是真实用户日志 |
| SGD / MultiWOZ / Taskmaster | 待接入 | CC-BY-SA-4.0 / MIT / CC-BY-4.0 | 多领域任务型对话 |
| TWCS | 待接入 | CC-BY-NC-SA-4.0 | 真实客服话术，仅内部非商业，不进入公开包 |
| NaturalConv / DuRecDial / SROIE | 受限 | 非商业/不明确 | 本地研究，不进入公开数据包 |

完整来源和再分发约束见 `eval/manifest.json`。

### 标签来源

- CrossWOZ 的期望动作来自原始 `dialog_act`（`label_source=dialog_act`），不使用 policy 关键词。
- FAQ seed 是人工 seed 标签（`label_source=manual_seed`）；policy 规则与这些标签同源，因此 FAQ 部分的动作一致率只能用于冒烟，不能当模型质量。
- 真实评测需要独立人工标注或 M4 业务服务产出的动作，不能由 policy 自证。

## 目录

```text
eval/
├── manifest.json          # 来源、License、再分发约束
├── schema.py              # Conversation / Turn / TicketFields
├── loaders/crosswoz.py    # CrossWOZ -> schema
├── policy.py              # 网关对照的 rule / multi_signal policy
├── business.py            # Java API 回放和副作用检查
├── runner.py              # 逐轮调用网关，记录动作/成本/Trace
├── scorer.py              # 按动作分母、成本、延迟、失败样本
├── run.py                 # CLI
└── datasets/seed/         # 可提交的真实/改写 seed
```

## 网关对照

```bash
./scripts/dev-postgres.sh start

cd services/gateway
.venv/bin/python -m eval.run \
  --dataset eval/datasets/seed \
  --profile all_cheap \
  --run-id baseline-2026-12-13 \
  --output eval/reports/all_cheap.md
```

`--run-id` defaults to a printed new ID. Resume a failed run with the same ID and identical dataset, profile, provider model, budget, token limit and prompt version. Use a new ID when any of those inputs change. The JSON report records the run ID and failed request IDs, and the CLI exits non-zero when any request fails.

`--profile` 可选：`rule`、`all_cheap`、`all_strong`、`multi_signal`。

- `all_cheap` / `all_strong` 通过 eval-only `force_tier` 固定模型，用于基线对比；
- `force_tier` 只在开启 GATEWAY_EVAL_MODE 的独立实例生效，生产默认忽略；
- 真实 Provider 通过 `GATEWAY_CHEAP_*` / `GATEWAY_STRONG_*` 环境变量接入；未配置时使用 FakeProvider。

## 网关对照的 FakeProvider 冒烟模式

如果两个 Provider 都是 FakeProvider，报告会标注 **Smoke mode**：

- 动作准确率只验证 runner/scorer 是否能跑通，不代表模型质量；
- answer hit rate 为 0 是预期，因为 FakeProvider 不会生成参考答案；
- 不要把 smoke 报告写进简历或当成路由收益证据。

## 指标

- 每个动作的 support / precision / recall / F1；
- 漏升级率、误升级率；
- 单会话成本、总成本、P95 延迟；
- answer hit rate（有参考答案的 turn）；
- support < 30 标记 `exploratory`；不报告“显著提升”。

## Java 业务回放

使用独立 PostgreSQL 测试库，启动 [Python 网关](../README.md) 和 [Java 业务服务](../../business/README.md)。网关不配置两档 Provider 的地址和密钥即可使用 FakeProvider。回放会真实写入会话、工单、转人工事件和账本，使用服务端的 Provider 和 business 预算。不要指向生产环境。

在 `services/gateway` 下执行以下命令。

```bash
.venv/bin/python -m eval.business --base-url http://127.0.0.1:8080 --strict \
  --run-id business-contract-2026-12-13 \
  --output eval/reports/business.md
.venv/bin/python -m eval.business --base-url http://127.0.0.1:8080 \
  --dataset eval/datasets/seed --output eval/reports/business-seed.md
```

- `--run-id` 默认打印新任务 ID。重跑必须复用原 ID 和相同样本。业务服务按该 ID 与 conversation ID 幂等找回原会话，逐用户轮复用原键。
- 默认的 [5 段手写契约样本](datasets/business/contracts.jsonl) 共 10 个用户轮，覆盖 FAQ 引用、补充后命中、连续无资料转人工、缺订单号追问、草稿、主动转人工和拒答。每段通过稳定创建键恢复会话，逐用户轮使用稳定幂等键。每轮回读持久化响应与当前会话。消息的 `ticketCount` 表示本轮关联数，会话的计数等于截至当前出现的不同工单数。草稿另读工单详情，回答按请求 ID 回读 Trace 并核对会话。
- 执行或协议错误总是以非零状态退出。`--strict` 也会因最终动作、逐轮动作、标注字段、预期资料 ID 不符，或费用未知、跳过轮次而失败。转人工之后停止发消息，单列由转人工和错误导致的跳过轮数。无来源标注时不判断相关性。标签只参与评分。
- JSON 保留脱敏后的观测信息，包括会话、业务和网关请求 ID、决策原因、来源 ID 和耗时。报告不写消息原文、回复或工单字段值。P95 只计消息 POST。已知成本汇总成功 Trace 的人民币费用，UNKNOWN 单列，费用不齐时不报平均值。超额时 Trace 金额可能高于实际预算扣减。
- 最终动作按最后执行的动作与会话标签比较。工单字段 F1 按最后一张草稿中有标注的字段做精确匹配。来源命中要求包含全部预期 ID，不能证明回答逐句有依据。seed 中 CrossWOZ 的任务领域与演示知识库不同，提前转人工会降低覆盖率。两套小样本均仅作探索或回归，不能代表真实模型效果。

## 扩展规则

1. 先用 `loaders/crosswoz.py` 接入完整 CrossWOZ test set；
2. 按 License 接入 SGD / MultiWOZ / Taskmaster；
3. TWCS / NaturalConv / DuRecDial / SROIE 只本地研究，不进入公开包；
4. 按 `source + template_family + 原始会话族` 分组切分 70/30；
5. 关键动作（工单/转人工/无法解决）尽量达到 n ≥ 30，不足则标探索性；
6. 不为了接近 80 段重复同一模板。
