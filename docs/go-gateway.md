# Go 网关契约

在线服务迁到 Go。Java 继续调用 HTTP 和 SSE，Python 通过隔离的 HTTP 实例运行网关评测。旧 Python 服务保留用于协议对照和回退，不参与 Go 的路由决策。沿用现有数据库及金额单位。

## 切换条件

- 普通调用在出站前原子认领和预留，同键只执行一次。成功响应、Trace 和结算在同一事务写入。缺用量保留预留，超额单列。
- 首个可见文本或工具参数之前最多回退一次，每次独立预留。首段后故障不得拼接，缺终帧和取消保留未知用量。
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
