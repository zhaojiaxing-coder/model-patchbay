# Go 网关契约

在线服务迁到 Go。Java 继续调用 HTTP 和 SSE，Python 通过隔离的 HTTP 实例运行网关评测。旧 Python 服务保留用于协议对照和回退，不参与 Go 的路由决策。沿用现有数据库及金额单位。

## 从一次请求学 Go 网关

Go 模块在 [services/gateway/online](../services/gateway/online/)。从仓库根目录执行下面的命令。首次使用需要本地有 Go 构建镜像，Docker 可以自行拉取。测试容器关闭外部网络，只读挂载源码，无需 PostgreSQL、Redis 或模型密钥。

```bash
make gateway-go-unit

# 如果本机已有镜像站提供的 Go 镜像，可以直接指定
make gateway-go-unit GO_IMAGE=docker.m.daocloud.io/library/golang:1.26-bookworm
```

从一条“退款多久到账？”的 FAQ 请求入手。先预测选哪档模型，再预测断流时客户端会收到什么、账本会留下什么。每次只改变一个条件。

| 练习 | 读代码和改测试 | 验证结果 |
|---|---|---|
| 1. 写表驱动测试 | 在 [routing](../services/gateway/online/internal/routing/) 用同一段对话分别传入普通模式和评测模式，任务为 `faq_answer`，默认策略为 `rule`，请求指定 `force_tier=strong` | 在线选 cheap，评测选 strong。再用 fake-cheap 的价格计算一个输入 token 和一个输出 token 的费用，合并后向上取整为 1 微元 |
| 2. 读 SSE 事件 | 在 [provider](../services/gateway/online/internal/provider/) 用本地模拟上游依次发送工具名称、参数片段和异常数据 | 仅有工具名时仍允许回退，首段非空工具参数到达后禁止切换模型。用 [TestStreamBoundaries](../services/gateway/online/gateway_test.go) 验证完整请求 |
| 3. 跟踪取消 | 在 [chat.go](../services/gateway/online/chat.go) 找到请求上下文传给上游的位置，再看 `TestCancel` 如何在首段后关闭下游连接 | 上游收到取消。缺少可信用量时账本保留预留。解释为什么结算需要有独立超时的上下文 |
| 4. 验证并发重放 | 阅读 [TestRecovery](../services/gateway/online/internal/ledger/ledger_test.go)，在并发起跑处和失败回滚后查看预算断言 | 同键并发只有一次认领成功。预留 9、实际 13 时，支出增加 9，超额记录 4。重复结算不能再扣款 |

前两步可以先看 `TestSelectProfilesAndOverrides` 和 `TestDeltaVisibleCommitPoints` 的子测试输出。第 2 步的完整请求测试和第 3、4 步需要独立的集成环境，按下文的验证入口运行 `make gateway-go-test`。判断故障时先按 `request_id` 找 Trace，再按 `attempt_no` 数出站尝试。一条请求可能有两次预留，只有一次最终回复。

## 流式故障与性能实验

从根目录运行 [Docker 实验脚本](../scripts/gateway-lab.sh) 的四个入口。按需设置 `GO_IMAGE`、`POSTGRES_IMAGE` 和 `GOPROXY`。容器只读挂载 Go 源码。压测和演练创建单独的临时 PostgreSQL，结束时清理容器和网络。上游由本地 HTTP 服务模拟，所有实验均无需真实 Provider 密钥。

```bash
make gateway-go-drill
make gateway-go-load GATEWAY_LOAD_REQUESTS=500 GATEWAY_LOAD_CONCURRENCY=16
make gateway-go-bench
make gateway-go-profile
```

1. **P2 背压与取消**。先读 [stream.go](../services/gateway/online/stream.go)，再看 [stream_test.go](../services/gateway/online/stream_test.go)。每次回调同步写入并刷新一帧，慢读端会暂停后续解析。每帧有 15 秒写入时限，写完清零，超时后取消上游。对比仅给工具名、给出参数、断开连接三种情况，检查有没有第二次预留、已知费用和 UNKNOWN。测试会缩短写入时限，使用真实 TCP 慢读端。
2. **P3 并发与性能**。[压测](../services/gateway/online/gateway_bench_test.go) 轮换两档模型和 JSON、SSE 两种协议。请求数范围为 1–100000，并发范围为 1–256。固定请求数再改变并发，观察吞吐、P50/P95/P99、错误数和客户端到网关的连接复用率。上游连接新建频率另见 [Provider 基准](../services/gateway/online/internal/provider/provider_bench_test.go) 的 `new-conns/op`。端到端耗时含测试库事务和本地 HTTP 往返，不能外推生产容量。
3. **P3 采样**。运行 profile 后检查终端里的 CPU 与累计分配排行。原始文件在忽略目录 `tmp/gateway-profile.*/` 下，分别为 routing 和 provider 的 `.cpu`、`.mem`。累计分配量会随采样时长增加。比较同一基准的 `B/op` 和 `allocs/op`，避免把累计分配量当成常驻内存。网关不开放调试端口。
4. **P4 故障演练**。[TestDrillFaultScenarios](../services/gateway/online/drill_test.go) 经过真实 HTTP 服务、数据库和本地 OTLP 接收器。检查首次失败后回退、首段后断流、取消、拦截、幂等重放和预算不足。HTTP 200 只表示流已开始，判断成功还要看终帧与 `gateway_chat_outcomes_total`。用 Trace 中的 request ID 对照账本里的 attempt。Prometheus 标签不含请求 ID。

以下查询分别查看进行中的流、回退结果、上游调用 P95 及遥测队列丢弃。上游调用时间包含同步写下游的等待，定位瓶颈时还需比较首段延迟和流的总时长。

```promql
sum(gateway_streams_in_flight)
sum by (reason, result) (rate(gateway_fallbacks_total[5m]))
histogram_quantile(0.95, sum by (le, provider, stream) (rate(gateway_provider_call_duration_seconds_bucket[5m])))
sum(rate(gateway_otlp_spans_total{result="dropped"}[5m]))
```

## P5 离线选档

阅读[证据与盲评格式](../services/gateway/eval/README.md)和[优化器](../services/gateway/eval/optimize.py)。开发集先筛质量与延迟，再比较每轮总费用。留出集只核验开发集胜者和 rule。证据不足时保留 rule，命令不会写入线上配置。下文的 `eval.matrix` 只生成模拟数据，可用于验证拒绝路径。

## 切换条件

- 普通调用在出站前原子认领和预留，同键只执行一次。成功响应、Trace 和结算在同一事务写入。缺用量保留预留，超额单列。
- 首个可见文本或工具参数之前最多回退一次，每次独立预留。首段后故障不得拼接。上游正常读到 EOF 但缺少 `[DONE]` 时标记回复不完整，已有可信用量仍按实结算。缺少可信用量或出站后客户端取消时保留预留。
- 不回收存活实例的预留。失去所有者连接后禁止新预留，保留已完成响应重放。
- 评测使用相同网关内核，显式隔离测试预算与路由覆盖。使用 FakeProvider 或本地模拟上游核对调用次数、响应、Trace、预算和重放。

## 本地运行

从仓库根目录使用 Docker 和 Compose。下列入口仅启动 FakeProvider，不继承宿主机的真实 Provider 密钥。两个实例复用同一镜像，账本分别存入独立的 PostgreSQL 卷。数据库密码用项目专用的稳定值，已有卷重新启动时沿用原值。

```bash
# 先通过环境变量设置 GATEWAY_DB_PASSWORD 和 GATEWAY_EVAL_TOKEN
make gateway-run
curl -fsS http://127.0.0.1:8000/health
make gateway-eval
curl -fsS http://127.0.0.1:18001/health
```

Java 保持 GATEWAY_BASE_URL=http://127.0.0.1:8000。评测实例在 18001，Python 通过 EVAL_GATEWAY_URL 连接。只在评测实例开启 GATEWAY_EVAL_MODE=true，使用独立的 GATEWAY_EVAL_TOKEN。它和 Java 的 EVAL_WORKER_TOKEN 分开配置。正常网关不注册预算初始化、汇总和实验配置接口，忽略请求里的强制档位与策略。关闭用 make gateway-stop，保留数据卷。

如需切换镜像源，给 make 传 GO_IMAGE、POSTGRES_IMAGE 和 GOPROXY。直接使用镜像时用 GATEWAY_DATABASE_URL 指向容器可达的数据库，端口映射限定在回环地址。支持原有 GATEWAY_CHEAP_*、GATEWAY_STRONG_* 配置，每组 BASE_URL 与 API_KEY 必须一起设置。OUTBOUND_REDIS_URL 留空时跳过分布式准入。配置 OTEL_EXPORTER_OTLP_TRACES_ENDPOINT 后以 OTLP/HTTP JSON 发送请求和出站跨度，队列满时丢弃遥测。指标端点为 /metrics。

## 评测和回退

在 services/gateway 运行以下命令。Python 环境使用项目现有的 dev、worker 依赖。eval.catalog 只把端点摘要和配置写入清单。切换版本后重新生成清单，更新 Java 的 EVAL_MANIFEST 并重启 Java 任务服务。旧任务使用旧部署完成或以新的 run ID 重新提交。不要改写已经冻结的输入。

```bash
.venv/bin/python -m eval.catalog > /tmp/patchbay-manifest.json
.venv/bin/python -m eval.run --run-id go-smoke
.venv/bin/python -m eval.matrix
.venv/bin/python -m eval.business --base-url http://127.0.0.1:8080 --strict
```

评测 Worker 和 CLI 通过 HTTP 访问 Go 网关。矩阵只允许两档均使用 FakeProvider。业务回放走 Java，需同步核对在线与评测实例的实际模型配置。网关评测和业务回放分别使用独立账本，演练脚本中的 GATEWAY_DATABASE_URL 指向可供脚本核账的评测库。回退时先停止新流量并等在途请求结束，再用相同账本、模型配置和端口启动 make gateway-reference。切勿把未确认的 UNKNOWN 直接释放。Python 参考网关不提供 Go 评测控制接口。

## 验证入口

- 在 online 目录运行 go vet ./... 和 go test -race ./...，提供专用 GATEWAY_TEST_DATABASE_URL 与 OUTBOUND_TEST_REDIS_URL。容器运行可用根目录的 make gateway-go-test，数据库地址要从容器内可达。
- 对照测试需要各自独立、余额相同的两个 FakeProvider 实例。设置 TEST_GATEWAY_PARITY=1、REFERENCE_URL、GO_URL，执行 pytest。使用 TEST_GO_EVAL=1 时另需上述隔离评测实例。CI 的临时数据库随作业销毁。
- 同一 run ID 重跑时复用已提交结果，路由源码或输入发生变化时拒绝重跑。FakeProvider 的命中率不代表模型质量。
