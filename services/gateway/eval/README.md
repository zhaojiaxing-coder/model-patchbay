# M3 Evaluation Harness

M3 的目标是建立可复跑的评测闭环，M4 的 Java 业务服务接入后复用同一 runner。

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
├── policy.py              # M3 的 rule / multi_signal policy（M4 替换为 Java）
├── runner.py              # 逐轮调用网关，记录动作/成本/Trace
├── scorer.py              # 按动作分母、成本、延迟、失败样本
├── run.py                 # CLI
└── datasets/seed/         # 可提交的真实/改写 seed
```

## 运行

```bash
./scripts/dev-postgres.sh start

cd services/gateway
.venv/bin/python -m eval.run \
  --dataset eval/datasets/seed \
  --profile all_cheap \
  --output eval/reports/all_cheap.md
```

`--profile` 可选：`rule`、`all_cheap`、`all_strong`、`multi_signal`。

- `all_cheap` / `all_strong` 通过 eval-only `force_tier` 固定模型，用于基线对比；
- `force_tier` 只在 `create_app(eval_mode=True)` 下生效，生产默认忽略；
- 真实 Provider 通过 `GATEWAY_CHEAP_*` / `GATEWAY_STRONG_*` 环境变量接入；未配置时使用 FakeProvider。

## FakeProvider 冒烟模式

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

## M4 接口契约

`TurnResult` 已预留 M4 字段：

- `session_id` / `turn_id` / `idempotency_key`
- `ticket_count` / `ticket_fields`
- `handoff_state`
- `business_trace_id`

M3 只填 `session_id`、`turn_id`、`idempotency_key`，工单/转人工字段保持空值；M4 的 Java API 必须填这些字段并让 runner 断言副作用。

## 扩展规则

1. 先用 `loaders/crosswoz.py` 接入完整 CrossWOZ test set；
2. 按 License 接入 SGD / MultiWOZ / Taskmaster；
3. TWCS / NaturalConv / DuRecDial / SROIE 只本地研究，不进入公开包；
4. 按 `source + template_family + 原始会话族` 分组切分 70/30；
5. 关键动作（工单/转人工/无法解决）尽量达到 n ≥ 30，不足则标探索性；
6. 不为了接近 80 段重复同一模板。
