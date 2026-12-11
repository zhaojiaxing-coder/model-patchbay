# 自动化 Review 流程 v1.0

> 目标：用“高水平规划 → 经济模型执行 → 高水平定点复核”控制成本，同时保证 P0/P1 被独立验证。

## 1. 角色

| 角色 | 模型档位 | 职责 |
|---|---|---|
| Planner | 高水平，`high` | 定范围、风险地图、P0/P1/P2 checklist、证据要求 |
| Executor | 经济模型 | 跑测试/静态检查、读代码、收集 findings，只读不改 |
| Final Reviewer | 高水平，`high` | 逐条复核，P0/P1 独立重读代码，给最终修复清单 |

`max` 只用于高难复杂问题，并预估耗时；普通并行评审用 `high`，简单任务可用 `medium`。

## 2. 流程

1. **冻结范围**：明确本次审什么、不审什么；引用需求/架构文档。
2. **Planner 产出**：
   - 审查目标与非目标；
   - Top N 风险点（文件/函数/失败场景）；
   - Checklist（P0/P1/P2）；
   - Executor 步骤；
   - Final Reviewer 复核重点；
   - 完成标准。
3. **Executor 执行**：
   - 先跑测试与静态检查；
   - 再读代码；
   - findings 必须带证据；
   - 不改代码、不改数据库结构。
4. **Final Reviewer 复核**：
   - 逐条 `CONFIRMED / PLAUSIBLE / REJECTED`；
   - P0/P1 必须独立重读代码；
   - 指出误报/漏报；
   - 输出“M2 前必须修 / 可延后 / 测试必须补”。
5. **修复阶段**（可选）：
   - 高水平模型出修复计划；
   - 经济模型改代码；
   - 高水平模型 review diff。

## 3. Finding 格式

```yaml
id: P0-1
severity: P0        # P0 / P1 / P2
title: 结算金额可超过预留
trigger: 供应商返回 usage 大于预留上界
evidence:
  - file: services/gateway/app/ledger.py
    line: 252
    code: "spent_micros = spent_micros + actual_micros"
impact: 预算被击穿为负，后续请求持续 402
existing_tests: 无
missing_tests:
  - settle actual > reserved 时 spent 不超过 reserved
repro: "settle 0.01 预算，actual=10.00，查询 available"
confidence: CONFIRMED
```

## 4. 严重度

- **P0**：资金/数据/安全不变量被破坏；必须立即修。
- **P1**：错误路径泄漏、账本失真、可复现的业务错误；M2 前必须修。
- **P2**：一致性、校验、测试隔离、导入副作用；可延后但要记 issue。

## 5. 证据要求

- 必须有 `file:line` 和具体代码行为；
- 能复现的给命令/测试；
- 不能复现的标 `PLAUSIBLE` 或 `NEEDS-VERIFICATION`；
- 不允许只写“建议加日志/加测试”；
- “pytest 通过”不能替代 review 结论，也不能证明未覆盖的不变量。

## 6. 完成标准

- 指定文件与最近提交范围都纳入；
- 测试/静态检查结果、环境限制、未覆盖风险明确记录；
- 每条 finding 有可核查证据；
- Final Reviewer 对 P0/P1 给出明确 verdict；
- 实现正确性最终由 pytest / CI / 并发与异常复现决定，不由模型投票决定。

## 7. 本仓库的默认检查

```bash
./scripts/dev-postgres.sh start
cd services/gateway
.venv/bin/pytest -q
.venv/bin/ruff check app tests
```

并发/异常场景至少覆盖：预算竞争、重复结算、超预留、未知 usage、Provider 异常、Trace/账本分裂、启动恢复。
