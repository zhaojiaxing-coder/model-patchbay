# Contributing

先读 `AGENTS.md` 和 `docs/` 下的需求、架构、评测文档。代码行为与文档冲突时，先改文档。

## 本地环境

默认入口为 [Go 网关](docs/go-gateway.md)。下面的 Python 服务用于协议对照与回退。

```bash
./scripts/dev-postgres.sh start

cd services/gateway
python3 -m venv .venv
.venv/bin/pip install -e ".[dev,worker]"
```

国内网络可先 `source scripts/mirrors.sh`，再安装依赖。

## 常用命令

```bash
./scripts/dev-postgres.sh start
./scripts/dev-postgres.sh stop

cd services/gateway
.venv/bin/pytest -q
.venv/bin/ruff check app tests

.venv/bin/uvicorn app.main:create_app --factory --reload --port 8000
```

## 提交前检查

- `pytest` 全绿；
- `ruff check` 无错误；
- 新增/修改的 P0/P1 行为有回归测试；
- 不提交 `.env`、`.venv`、`.pgdata`、`*.egg-info`、真实 key；
- 只暂存明确路径，提交前看完整 staged diff。

## 分支与提交

- 从 `main` 拉分支：`feat/...`、`fix/...`、`docs/...`。
- 提交格式：`<type>(scope): 中文摘要`。
- 正文说明：原问题、为什么这样改、对使用者/维护者的影响。
- 不兼容变更写清迁移方式。

## PR 检查清单

- [ ] 范围与 `docs/00-requirements.md` 一致
- [ ] 账本不变量仍成立（`spent + reserved <= limit`）
- [ ] 失败路径释放/标记预留，写 Trace
- [ ] 新增测试覆盖正常与异常路径
- [ ] 没有绕过网关直接调 Provider
- [ ] 没有把 key、用户数据写进日志/Trace
- [ ] 文档/ADR 已同步

## Review

默认使用 `docs/06-review-workflow.md` 的 Planner → Executor → Final Reviewer 流程。P0/P1 必须由 Final Reviewer 独立重读代码确认。
