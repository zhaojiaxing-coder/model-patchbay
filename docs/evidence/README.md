# 本地验收与复跑

仅使用空的演示库。先设置随机的 EVAL_PASSWORD 和独立的 KB_ADMIN_TOKEN，运行 `./scripts/middleware.sh up-full`。两个业务进程分别配置 SERVER_PORT 为 18081 和 18082，工作目录 services/business，均用 `mvn spring-boot:run`。连接参数如下。

```bash
export DB_URL=jdbc:postgresql://127.0.0.1:55434/model_patchbay_vectors
export DB_USERNAME=patchbay DB_PASSWORD="$EVAL_PASSWORD"
export KB_ENABLED=true KB_WORKER=true EVAL_RELAY=true
```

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

## 选模实验

在 services/gateway 使用专用 GATEWAY_DATABASE_URL 运行 `.venv/bin/python -m eval.matrix`，输出 eval/reports/matrix.json。该命令仅允许 FakeProvider。生产配置 ROUTING_PROFILE 默认 rule，恢复 rule 并重启即可回切。普通请求不能通过 metadata 强制选择策略。实验进程使用与线上相同的 AttemptPlanner，冻结用户轮次，按关键词、用户上下文字符数和前一轮风险组合选模。缺少可靠证据分数时不使用该特征。

[模拟对照](routing.json)使用 seed 留出集 8 段、45 轮，每种策略 3 个独立运行 ID。按会话重采样 2,000 次计算相对静态策略的每会话模拟费用差区间。静态 492 微元，多信号 4,245 微元，去掉长度信号为 574 微元。费用为 attempts.settled_micros 之和，已含超额。按任务的动作标签无法证明生成内容正确，不能据此切换默认策略或推算线上收益。待补独立标注、盲评和真实模型对照。
