# M7 FAQ 检索与引用链路

M7 交付一个能够演示、复跑和追溯来源的 FAQ 基线。语料是演示知识库，退款时间等文本不代表实际商家政策。

## 验收与证据

- `FaqServiceTest`：退款口语改写、发票、续费命中；空白、泛问及无关问题无命中；Top 3 上界、排序稳定、去重和 limit 边界。
- `GuardrailRecoveryTest`：普通和流式均将返回资料正文注入网关；来源 ID/版本可从初次响应、幂等重放、数据库快照及会话 GET 读回；重放不调用网关；未命中只返回空来源。
- `ChatPage.test.tsx`：完成回答展示可展开的来源标题、正文、ID、版本；下一轮不会覆盖上一轮来源；无资料有明确提示。来源显示为候选参考资料，不声称验证回答。

运行：

```bash
BUSINESS_TEST_DB_URL=jdbc:postgresql://127.0.0.1:55432/patchbay_guardrail_fc5dae4_t3 rtk test mvn -q -f services/business/pom.xml test
cd frontend
npm test
npm run build
```

## 取舍与后续重评

先选本地关键词基线，使文档版本、排序、来源快照及回放行为可解释，也不增加 embedding 成本和外部依赖。局限是同义改写覆盖依赖关键词维护、没有指代消解，也不能判断模型是否忠实引用。未命中的 Prompt 约束不构成防幻觉保证，仍需真实模型的生成质量评测。

当知识库规模和改写测试证明关键词召回不足时，再比较 BM25、向量及混合检索，并以固定标注集报告 Recall@k、无关命中率和成本。届时可在 Java FAQ 模块内引入文档入库、embedding、pgvector；所有生成调用仍走 Python 网关。

浏览器共享控制工具返回 HTTP 502，原生备用控制超时，桌面与移动端视觉未实测。DOM 测试和生产构建不能替代视觉验收。
