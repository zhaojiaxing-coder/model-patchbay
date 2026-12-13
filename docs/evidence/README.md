# 本地验收与复跑

## 本地演示环境

下列命令从仓库根目录执行。适用于新的隔离演示库。本机使用独立 docker-compose，使用 Compose 插件时将命令换成 docker compose。已有 Docker 数据卷时沿用初始化密码，避免覆盖任何已有配置。准备 Java 21、Maven、Python 3.12、Node 22 和 Chrome，依赖安装在项目内，中间件使用 Docker。仅接入 FakeProvider，不设置真实模型密钥。

```bash
unset GATEWAY_CHEAP_API_KEY GATEWAY_STRONG_API_KEY GATEWAY_CHEAP_BASE_URL GATEWAY_STRONG_BASE_URL
export EVAL_PASSWORD="${EVAL_PASSWORD:-$(openssl rand -hex 24)}"
export EVAL_WORKER_TOKEN="$(openssl rand -hex 32)" KB_ADMIN_TOKEN="$(openssl rand -hex 32)"
export EVAL_MANIFEST="$(mktemp)" EVAL_API=http://127.0.0.1:18080
export EVAL_RELAY=true SERVER_PORT=18080 GATEWAY_BASE_URL=http://127.0.0.1:18000
export DB_URL=jdbc:postgresql://127.0.0.1:55434/model_patchbay_vectors
export DB_USERNAME=patchbay DB_PASSWORD="$EVAL_PASSWORD" KB_ENABLED=true KB_WORKER=true
export GATEWAY_DATABASE_URL="postgresql://patchbay:$EVAL_PASSWORD@127.0.0.1:55433/model_patchbay"
export OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:4318 OTEL_TRACES_SAMPLER_ARG=1.0
./scripts/middleware.sh up-full
# 新建空账本库，仅在首次初始化时执行
docker-compose -f docker-compose.middleware.yml exec -T postgres createdb -U patchbay model_patchbay
(cd services/gateway && python3.12 -m venv .venv && .venv/bin/python -m pip install -e '.[dev,worker,observability]')
(cd services/gateway && .venv/bin/python -m eval.catalog > "$EVAL_MANIFEST")
(cd services/gateway && .venv/bin/uvicorn app.main:create_app --factory --host 127.0.0.1 --port 18000) &
(cd services/business && mvn spring-boot:run) &
# 等待 Java /api/evaluations 可访问，再启动两个 Worker
(cd services/gateway && .venv/bin/python -m eval.worker) &
(cd services/gateway && .venv/bin/python -m eval.worker) &
(cd frontend && npm ci && npm run dev -- --host 127.0.0.1 --strictPort) &
```

服务共用上述环境。切换代码、路由、语料或部署地址后重新生成清单，同步重启 Java 与 Worker。清单中的业务知识库哈希来自随包 TSV。业务任务还会冻结当前资料版本、检索模式和发布序号。每轮执行前及最后一轮完成后读取 /api/evaluations/replay-input，发生切换或回滚即以 knowledge_changed 停止，不提交混合报告。该检查不阻塞发布，在途调用仍可能产生费用。升级前排空旧任务，升级后重新生成清单并同步发布 Java 和 Worker。无限额的本地 FakeProvider 示例不设置 OUTBOUND_REDIS_URL。启用共享限流时给网关和 Worker 设置该地址，默认桶每分钟 60 次，不适合直接复跑整组矩阵。使用真实模型前应单独核定预算、调用速率和质量标签。关闭提交用 EVAL_ACCEPT=false，待任务排空后再关 Relay。

## 桌面网页

访问 http://127.0.0.1:5173/ 。先按下方知识库发布小节完成资料发布。在相同环境运行以下命令。脚本会创建会话和一份开发集评测，使用新的运行 ID。浏览器对 Java 的请求经 Vite 代理，前端不持有服务端密钥。

```bash
cd frontend
npm run test && npm run build
./node_modules/.bin/playwright install ffmpeg
PATCHBAY_FAKE_DEMO=1 npm run test:e2e
```

[端到端脚本](../../frontend/e2e/demo.mjs)检查示例填充、发送、跳转 Trace、草稿保留、键盘焦点、按新运行 ID 核对报告、四路检索、十组策略及页面宽度。测试 34 项通过。输出在 frontend/test-results。两种桌面窗口均检查了五个页面，截图见 [desktop](desktop/)，录屏为 [1440×900](desktop/1440.webm) 与 [1280×720](desktop/1280.webm)。可在构建时用 VITE_EXPERIMENTS=off 隐藏扩展面板。录屏还覆盖首段前回退、半途断流与手动停止。

复现录屏时，用以下第一条命令替换普通网关启动命令。第二条命令替换默认端到端命令。仅在专用空演示环境启用，断流可能产生需要核对的模拟预留。

```bash
(cd services/gateway && PATCHBAY_FAKE_DEMO=1 PYTHONPATH=. .venv/bin/python ../../scripts/demo-gateway.py) &
(cd frontend && PATCHBAY_FAKE_DEMO=1 DEMO_FAILURES=1 npm run test:e2e)
```

[演示网关](../../scripts/demo-gateway.py)只监听本机并固定使用模拟模型。发送“退款多久到账？演示回退”可查看首选释放与回退结算。将后缀改为“演示断流”或“演示停止”可分别触发断流和慢速输出。断流后核对 FAILED，手动停止后查询服务端终态，允许取消前已完成的竞态。

## 观测与限流

在 services/gateway 下设置专用 GATEWAY_TEST_DATABASE_URL 和 OUTBOUND_TEST_REDIS_URL。测试仅清理自身唯一 scope。运行 `.venv/bin/pytest -q tests/test_distributed_admission.py tests/test_resilience.py`。两个 ASGI 应用使用各自的账本连接和 Redis 客户端，30 个请求通过 barrier 同时出发，10 次实际调用、20 次 429，已拒绝的 20 笔预留均释放，总预留归零。另有半开独占探测测试。

[诊断脚本](../../scripts/telemetry-drill.py)使用测试库，先预热 5 次。以相同的单并发请求在三个独立 Python 进程中各执行 50 次，均无 HTTP 错误。导出失败时仅导出器记录失败。下面的时间单位为毫秒，单轮本地样本不能证明性能优劣。

```bash
unset OUTBOUND_REDIS_URL OTEL_EXPORTER_OTLP_TRACES_ENDPOINT
for endpoint in '' http://127.0.0.1:4318 http://127.0.0.1:1; do
  PYTHONPATH=. PATCHBAY_FAKE_DEMO=1 OTEL_EXPORTER_OTLP_ENDPOINT="$endpoint" .venv/bin/python ../../scripts/telemetry-drill.py
done
```

| 导出 | 常规 P95 | 对照请求 | 阻塞请求 | 加锁 SQL 合计 | 连接池等待合计 | 首段 | 上游首段 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 关闭 | 8.993 | 9.032 | 137.887 | 129.741 | 0.017 | 87.097 | 82.225 |
| 本地 Collector | 8.169 | 8.787 | 137.826 | 129.225 | 0.018 | 86.652 | 82.474 |
| 端口不可达 | 8.629 | 8.960 | 137.840 | 129.287 | 0.017 | 85.215 | 80.723 |

脚本先用 pg_blocking_pids 确认同一预算行的阻塞，再运行另一 scope 作对照。首段注入一个不可见帧和 80 ms 等待，只有首个可见帧计时。随后首段前失败触发一次回退，首段后断流不回退，保留 104 微元预留，核账后清除测试数据。未对共享 Collector 进行停机操作。

Grafana 端口 3000，[看板](../../observability/dashboards/)和[告警](../../observability/alerts.yml)由仓库管理。Prometheus 端口 9090，网关、Java、Collector、PostgreSQL、RabbitMQ 共 5 个抓取目标已验证。Tempo 端口 3200，异步追踪样例 `28ad11c3eb3ab4e96bac1f063e5c441e` 涵盖任务提交、evaluation.run、网关 HTTP 和 Provider。追踪只在本地保留期内可查。发布等待、消费堆积与挂账分开核对，参见[故障演练](faults.md)。

## 知识库发布和检索

在上述环境额外启动两个业务实例，分别使用 SERVER_PORT=18081 和 SERVER_PORT=18082。使用相同的业务数据库和发布凭据。

V7 在有 vector 扩展的 PostgreSQL 创建 512 维列。普通 PostgreSQL 保留非向量模式，升级时需先准备支持扩展的新库。两个演示资料清单只在服务时间上不同。脚本会实际切换和回滚演示库，请勿对真实业务库执行。

```bash
for source in demo demo-hours; do
  curl -fsS -X POST -H "X-KB-Token: $KB_ADMIN_TOKEN" "http://127.0.0.1:18081/internal/knowledge/build/$source"
done
curl -fsS http://127.0.0.1:18081/api/knowledge
# 两个版本 READY，所有进程至少刷新一次后执行
python3 scripts/knowledge-drill.py
EVAL_API=http://127.0.0.1:18081 python3 scripts/retrieval-report.py > /tmp/retrieval.json
```

两个 Java 进程、真实 RabbitMQ 与 pgvector，两个版本各 14 块，4 个就绪回执。首次发布 32.26 ms，切换 22.43 ms，回滚 17.09 ms，均为本机单次 HTTP 耗时。切换和回滚各 20 次并发查询，三次发布后各 10 次查询。逐项检查返回版本与每个命中的版本后缀。保留旧 reader 至进程退出，适合演示规模。新实例未预热会收到 503。构建按文档提交，令牌和过期时间保护进度，过期后从已提交的文档继续。

[查询集](queries.tsv)按模板族拆分，标签为手写预期。预热一次，单线程逐条测量，使用模型自带 ONNX 权重，无远程推理。[原始结果](retrieval.json)包含版本、SHA-256、排序与分段耗时。recall_hit_mrr_reject 依次为 Recall@3、Hit@3、MRR@3、可回答拒绝率。向量通道先过滤余弦低于 0.65 的文档再融合。计时不含 HTTP，向量含嵌入，融合含全文与向量。留出 7 条可答、3 条无关，融合命中 6 条可答，Lucene 命中 4 条。两者均未命中无关样本。样本不足以推广，默认 Lucene，显式 KB_HYBRID=true 才切换。向量查询失败时保留同版本全文结果，业务库整体失联则不可用。

## 业务回放核对

桌面网页依次选择业务回放、新建评测、复用配置新建。在发布序号 3、版本前缀 642e8d16f638、Lucene 下，两次独立运行 fdb39ad9 和 c9a4fdf9 均完成 5 段 10 轮，费用覆盖 10/10，各 27 微元。使用 FakeProvider。早期随包资料的 20 微元属于另一套输入，不能直接比较。

## 选模实验

在 services/gateway 使用专用 GATEWAY_DATABASE_URL 运行 `.venv/bin/python -m eval.matrix`，输出 eval/reports/matrix.json。该命令仅允许 FakeProvider。生产配置 ROUTING_PROFILE 默认 rule，恢复 rule 并重启即可回切。普通请求不能通过 metadata 强制选择策略。实验进程使用与线上相同的 AttemptPlanner，冻结用户轮次，按关键词、用户上下文字符数和前一轮风险组合选模。缺少可靠证据分数时不使用该特征。

[模拟对照](routing.json)使用 seed 留出集 8 段、45 轮，每种策略 3 个独立运行 ID。按会话重采样 2,000 次计算相对静态策略的每会话模拟费用差区间。静态 492 微元，多信号 4,245 微元，去掉长度信号为 574 微元。费用为 attempts.settled_micros 之和，已含超额。按任务的动作标签无法证明生成内容正确，不能据此切换默认策略或推算线上收益。待补独立标注、盲评和真实模型对照。
