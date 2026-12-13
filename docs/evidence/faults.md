# 异步故障演练记录

2026-12-13，本机 Docker RabbitMQ 4、PostgreSQL 16、Java 21 和 Python 3.12。服务基线为 `e907fa5`。演练使用专用 Broker、独立业务库和唯一的运行 ID。只有测试进程会注入失败。网关使用 FakeProvider，模拟金额均为微元。

## Worker 进程退出

先准备[本地演示环境](README.md)，另开一个空的演练数据库和独立的 Broker。以下命令在仓库根目录执行，沿用本地演示的环境变量。请勿将演练实例指向日常队列。不要预先启动其他演练 Worker。

```bash
export RABBITMQ_DEFAULT_PASS="$EVAL_PASSWORD"
docker run -d --rm --name patchbay-drill -p 127.0.0.1:5684:5672 -p 127.0.0.1:15684:15672 \
  -e RABBITMQ_DEFAULT_USER=patchbay -e RABBITMQ_DEFAULT_PASS -e RABBITMQ_DEFAULT_VHOST=patchbay rabbitmq:4-management-alpine
docker-compose -f docker-compose.middleware.yml exec -T vector-db createdb -U patchbay patchbay_drill
export EVAL_MQ_PORT=5684 SERVER_PORT=18084 EVAL_API=http://127.0.0.1:18084
export DB_URL=jdbc:postgresql://127.0.0.1:55434/patchbay_drill EVAL_MANIFEST="$(mktemp)"
(cd services/gateway && .venv/bin/python -m eval.catalog > "$EVAL_MANIFEST")
(cd services/business && mvn spring-boot:run) &
# 等待 GET /api/evaluations 成功后
(cd services/gateway && PATCHBAY_FAKE_DEMO=1 PYTHONPATH=. .venv/bin/python ../../scripts/evaluation-drill.py)
```

[脚本](../../scripts/evaluation-drill.py)在四个时点让子进程直接退出，再启动两个正常 Worker，等待真实租约和重投。脚本核对结果的逐轮唯一性、原运行 ID、账本请求 ID 和实扣、14 个会话预算上限，停止所有 Worker 后再次查询报告。[第二次演练原始结果](worker-crashes.json)可逐任务核对。

| 退出点 | 退出时已保存轮数 | 最终领取次数 | 最终轮数 / 账本尝试 | 已知费用 / 未结 |
| --- | ---: | ---: | ---: | ---: |
| 领取后 | 0 | 2 | 42 / 42 | 345 / 0 |
| 第一次调用后，写回前 | 0 | 2 | 42 / 42 | 345 / 0 |
| 第三轮写回后 | 3 | 2 | 42 / 42 | 345 / 0 |
| 提交报告后，确认消息前 | 42 | 1 | 42 / 42 | 345 / 0 |

首次演练对写回前退出的运行执行 `.venv/bin/python -m eval.run --split dev --run-id abb78734-740b-4dcd-a074-70a4cdec6c4d`。重放前后均为 42 个请求、345 微元和零预留，逐请求金额匹配。每次复跑使用新生成的运行 ID。

## 单独执行的故障注入

以下为同一环境中的人工演练，未包含在自动脚本内。每组开始前记录队列深度，仅在隔离实例上操作。

- **确认后退出**。暂停演练 Worker。在空闲演练库给 outbox_events 安装临时 BEFORE UPDATE 触发器，在 evaluation.requested 首次写入 published_at 时调用 pg_sleep。看到队列深度 1、数据库事务等待且 published_at 仍为空后，强制终止演练 Java 进程。取消测试等待并移除触发器，重启服务，租约过期后同一事件再次发布。队列深度 2，任务 `33fa2f47-11b4-4204-a56d-c367367dad20` 的 publish_attempts 为 2，领取 1 次，完成 42 轮，报告 1 份。
- **缺失绑定**。在已连通的演练 Broker 暂时解除 evaluation.tasks.v1 对 model-patchbay.tasks 的 evaluation.# 绑定，提交任务。事件 `a27333d5-3bdb-4c4b-861c-3e811f70143f` 第一次返回 Unroutable，published_at 为空，任务保持 QUEUED。恢复同一绑定，第二次发布成功，领取 1 次，42 轮，报告 1 份。
- **重试耗尽**。演练 Worker 的 Run.execute 持续抛出可重试的 injected_timeout。任务 `bf9770b1-eae2-4a47-abd4-62281ec45b5b` 按 5、30、120 秒加抖动等待，最终 FAILED，claim_no=4，retry_count=3，generation=3。evaluation.failed 事件发布 1 次，evaluation.dead.v1 从 0 到 1，evaluation.tasks.v1 为 0。演练前已验证无法解析的消息经拒绝进入死信队列。
- **索引中断**。使用独立空库构建 demo。在 kb_builds.completed 写入 4 前使用同样的触发器暂停。强制退出 Java 后进度为 3/14。移除触发器，重启后等待租约恢复，状态 READY，failures=1，进度 14/14，kb_chunks 共 14 行。已验证最终数据完整性，本次没有统计模型内部执行次数。

可用以下只读查询配合 RabbitMQ 管理页核对，演练库会保留结果。关闭临时 Java 后可用 `docker stop patchbay-drill` 回收临时 Broker。

```sql
SELECT j.job_id, j.status, j.claim_no, j.retry_count, j.progress,
       (SELECT count(*) FROM evaluation_reports r WHERE r.job_id=j.job_id) AS reports
FROM evaluation_jobs j ORDER BY j.created_at;
SELECT job_id, event_id, generation, event_type, publish_attempts, published_at, last_error
FROM outbox_events ORDER BY available_at;
SELECT version, state, completed, total, failures,
       (SELECT count(*) FROM kb_chunks c WHERE c.version=v.version) AS chunks
FROM kb_versions v JOIN kb_builds USING(version);
```
