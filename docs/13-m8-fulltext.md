# M8 扩大知识库与全文检索

用户选择“检索能力升级：扩大知识库、加入全文检索或混合检索”。本轮交付嵌入式全文检索，保持现有来源快照和网关调用边界。

## 实现与取舍

- 使用 Apache Lucene 10.6.1 中文分词及 BM25，搜索标题、关键词、正文；保留 M7 关键词算法以便同语料对照。
- `faq/knowledge.tsv` 从 4 条增至 14 条，新增发票下载/更正、配送查询/地址修改、取消订单、重复付款、找回密码、换绑手机、会员到期、服务时间。每条标明演示政策，旧文档维持原版本。
- 索引在启动时构建在内存，writer 关闭后只有查询。应用重启发布新语料，不提供动态上传与热更新。Spring 销毁回调关闭 reader、analyzer、directory，关闭与读取由锁协调。
- 查询使用程序化词项，避免将用户输入解释为 Lucene 查询表达式。输入最多 4096 个 UTF-16 单位、32 个不同词项、Top 3，泛问词过滤，至少覆盖一半词项；这些是工程边界，不代表统计质量门槛。
- 选择成熟检索内核，避免在项目里自行实现分词和 BM25；暂不引入 Elasticsearch 服务、embedding、向量库或生成模型调用，后续按数据规模和召回证据重评。

API、SSE 与数据迁移均沿用 M7；`FaqHit.score` 内部从整数改为浮点相关性值，没有新增公开响应字段。M8 没有新增环境变量或运行权限。Maven 下载依赖后，运行时构建索引无网络请求、无磁盘索引写入。

官方来源：[Lucene 发布记录](https://lucene.apache.org/core/corenews.html)、[Lucene 10.6.1 中文分析器](https://lucene.apache.org/core/10_6_1/analysis/smartcn/index.html)。Context7 没有精确 10.6.1 文档，API 已补查 Maven 下载的 10.6.1 source jar，实际编译与测试通过。

## 验收来源与结果

断言依据是本轮 M8 需求及 M7 来源协议。以下是人工编写的功能回归例，不作为独立数据集效果证明：

| 场景 | 断言所检出的错误 |
|---|---|
| 应用商店、PDF 下载、物流单号 | 只搜关键词、未索引正文 |
| 发票抬头写错、退款到账、修改收货地址 | 泛资料压过具体资料、排序退化 |
| 全角 PDF、空输入、无关问题、查询语法字符 | 归一化缺失、误解析查询表达式、空态错误 |
| 长查询、limit 0/-1/100 | 查询工作量与结果上界失控 |
| 4 线程 barrier 同步后重复读取 | 共享查询状态污染或不稳定排序 |
| 两条同分文档逆序输入、重复关闭 | 同分无稳定规则、关闭不可重复、关闭后误用 |
| 普通/流式 PDF 下载请求 | 扩展资料未注入网关、响应与证据错配 |
| 同轮重放及持久化快照 | 重放调用模型、丢失或替换来源版本 |

最终命令：

```bash
BUSINESS_TEST_DB_URL=jdbc:postgresql://127.0.0.1:55432/patchbay_guardrail_fc5dae4_t3 \
  rtk test mvn -q -f services/business/pom.xml test
# 50 tests, 0 failures, 0 errors, 0 skipped

cd services/gateway
rtk test .venv/bin/pytest -q
# 89 passed, 1 warning
.venv/bin/ruff check app tests
# All checks passed!

cd ../../frontend
rtk test npm test
# 23 passed
rtk npm run build
# tsc --noEmit 和 Vite 构建成功
```

Java 使用真实独立 PostgreSQL 和本地模拟网关，普通/流式共享生产检索实现；本次没有调用真实 Provider。Lucene 日志提示可选 Java Vector API 模块未开启，本轮保持默认 JVM 参数；没有因此宣称性能收益。

## 本轮完整路径

下表列出 M8 相对开始时新增或继续修改的路径。工作区中其他改动来自前一轮修复、A 前端和 M7；本轮不暂存、不提交、不推送。

| 路径 | 原因 |
|---|---|
| `docs/00-requirements.md` | 增加 M8 范围和验收 |
| `docs/01-architecture.md` | 描述全文检索、边界、来源协议继承与生命周期 |
| `docs/13-m8-fulltext.md` | 本交付与验证记录 |
| `services/business/pom.xml` | 固定 Lucene core/smartcn 10.6.1 |
| `services/business/src/main/java/com/modelpatchbay/business/application/FaqService.java` | 默认走全文检索、保留关键词对照、关闭索引 |
| `services/business/src/main/java/com/modelpatchbay/business/infrastructure/faq/LuceneFaqIndex.java` | 新增只读索引、分词、字段权重、查询边界与资源关闭 |
| `services/business/src/main/java/com/modelpatchbay/business/domain/faq/FaqHit.java` | 浮点相关性分数 |
| `services/business/src/main/resources/faq/knowledge.tsv` | 新增 10 条版本化演示资料 |
| `services/business/src/test/java/com/modelpatchbay/business/faq/FaqServiceTest.java` | 全文、排序、边界、并发与生命周期回归 |
| `services/business/src/test/java/com/modelpatchbay/business/session/GuardrailRecoveryTest.java` | 双路径扩展资料和重放快照 |
| `services/business/src/test/java/com/modelpatchbay/business/session/SessionServiceTest.java` | 测试释放真实 FAQ 索引资源 |
| `services/business/src/test/java/com/modelpatchbay/business/session/StreamingSessionServiceTest.java` | 测试释放真实 FAQ 索引资源 |

## 验证边界

14 条均为项目演示语料。测试验证具体行为，尚无真实查询留出集、人工双标、Recall@k/误命中率报告，也没有验证真实模型逐句忠实性。当前结果不能用于声称优于向量或混合检索。关键词变体、长问句、只含数字的查询及多轮指代仍有召回限制。

本轮不改前端页面，没有浏览器验证；前轮 A 视觉验收的阻挡仍未解除。当前宿主没有 T3 委派工具，未执行高模型独立终审；以上由主线程代码核对、测试与依赖树检查得到。
