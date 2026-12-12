# 修复收口与 M7 验证记录

本轮保留工作区 diff，未暂存、提交或推送。`.codegraph/` 为起始已有及工具生成内容，不纳入交付。

## 最终验证

| 检查 | 结果 |
|---|---|
| Java：设置 BUSINESS_TEST_DB_URL 后 mvn -q test | 43 tests，0 failures，0 errors，0 skipped |
| 网关：pytest -q | 89 passed，1 warning |
| 网关：ruff check app tests | All checks passed |
| 前端：npm test | 23 passed |
| 前端：npm run build | tsc 与 Vite 成功 |
| git diff --check | 通过 |
| check-surface 及 --range 439db39 | 已核对；补查所有未跟踪交付文件 |

真实服务联调使用独立数据库 `patchbay_ui_acceptance_20261212`：普通请求返回 faq-invoice；同轮重放与初次数据相等；流式请求返回 faq-refund-timing；会话 GET 返回原来源快照。使用本地 FakeProvider，不验证真实生成模型质量。

浏览器：preview_status、preview_open 均遇 HTTP 502；备用原生浏览器控制超时。桌面 1440×900、移动端 390×844 的视觉和系统输入法仍未实测。T3 评审读取工具同样 HTTP 502，最新 M7 由主线程自检与测试验证，未声称高模型独立终审。

边界：旧历史出站遮蔽所有数字，Provider 因此失去历史订单号上下文；本地数据库保留原文。FAQ 为本地关键词检索及演示语料，参考资料不代表逐句事实验证。M7 没有新增依赖、环境变量、权限或迁移；既有 V3 只在隔离测试/验收库使用，未迁移真实业务数据。

## 当前差异完整路径

| 路径 | 原因 |
|---|---|
| [docs/00-requirements.md](00-requirements.md) | 范围、协议、取舍及验收说明 |
| [docs/01-architecture.md](01-architecture.md) | 范围、协议、取舍及验收说明 |
| [docs/10-m5-frontend.md](10-m5-frontend.md) | 范围、协议、取舍及验收说明 |
| [docs/11-m7-faq-evidence.md](11-m7-faq-evidence.md) | 范围、协议、取舍及验收说明 |
| [frontend/README.md](../frontend/README.md) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/App.tsx](../frontend/src/App.tsx) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/components/Icon.tsx](../frontend/src/components/Icon.tsx) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/components/TicketCard.tsx](../frontend/src/components/TicketCard.tsx) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/pages/ChatPage.test.tsx](../frontend/src/pages/ChatPage.test.tsx) | 交互恢复、工单、Trace 与来源回归 |
| [frontend/src/pages/ChatPage.tsx](../frontend/src/pages/ChatPage.tsx) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/pages/GatewayPage.test.tsx](../frontend/src/pages/GatewayPage.test.tsx) | 交互恢复、工单、Trace 与来源回归 |
| [frontend/src/pages/GatewayPage.tsx](../frontend/src/pages/GatewayPage.tsx) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/styles.css](../frontend/src/styles.css) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [frontend/src/types.ts](../frontend/src/types.ts) | A 工作台视觉、交互恢复及 FAQ 来源展示 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/contract/MessageView.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/contract/MessageView.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/contract/SendMessageResponse.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/contract/SendMessageResponse.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/ChatTurnService.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/ChatTurnService.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/faq/FaqService.java](../services/business/src/main/java/com/modelpatchbay/business/faq/FaqService.java) | 确定性检索、来源及不可变证据模型 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/GatewayChatService.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/GatewayChatService.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/GatewayHistory.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/GatewayHistory.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/SessionService.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/SessionService.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/StreamingSessionService.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/StreamingSessionService.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/ticket/application/TicketService.java](../services/business/src/main/java/com/modelpatchbay/business/ticket/application/TicketService.java) | 工单字段合并、独立列同步、行锁与幂等 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnService.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnService.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEntry.java](../services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEntry.java) | 确定性检索、来源及不可变证据模型 |
| [services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEvidence.java](../services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEvidence.java) | 确定性检索、来源及不可变证据模型 |
| [services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqSource.java](../services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqSource.java) | 确定性检索、来源及不可变证据模型 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnPersistCommand.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnPersistCommand.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/conversation/persistence/TurnMapper.java](../services/business/src/main/java/com/modelpatchbay/business/conversation/persistence/TurnMapper.java) | 业务分层、历史恢复、来源传递与持久化 |
| [services/business/src/main/java/com/modelpatchbay/business/ticket/persistence/TicketMapper.java](../services/business/src/main/java/com/modelpatchbay/business/ticket/persistence/TicketMapper.java) | 工单字段合并、独立列同步、行锁与幂等 |
| [services/business/src/main/resources/faq/knowledge.tsv](../services/business/src/main/resources/faq/knowledge.tsv) | 版本化演示 FAQ 语料 |
| [services/business/src/test/java/com/modelpatchbay/business/faq/FaqServiceTest.java](../services/business/src/test/java/com/modelpatchbay/business/faq/FaqServiceTest.java) | 工单并发、拦截恢复、检索及来源快照回归 |
| [services/business/src/test/java/com/modelpatchbay/business/conversation/GuardrailRecoveryTest.java](../services/business/src/test/java/com/modelpatchbay/business/conversation/GuardrailRecoveryTest.java) | 工单并发、拦截恢复、检索及来源快照回归 |
| [services/business/src/test/java/com/modelpatchbay/business/conversation/SessionServiceTest.java](../services/business/src/test/java/com/modelpatchbay/business/conversation/SessionServiceTest.java) | 工单并发、拦截恢复、检索及来源快照回归 |
| [services/business/src/test/java/com/modelpatchbay/business/conversation/StreamingSessionServiceTest.java](../services/business/src/test/java/com/modelpatchbay/business/conversation/StreamingSessionServiceTest.java) | 工单并发、拦截恢复、检索及来源快照回归 |
| [services/business/src/test/java/com/modelpatchbay/business/ticket/TicketDecisionTest.java](../services/business/src/test/java/com/modelpatchbay/business/ticket/TicketDecisionTest.java) | 工单并发、拦截恢复、检索及来源快照回归 |
| [services/gateway/app/main.py](../services/gateway/app/main.py) | 拒绝 Trace 元数据脱敏 |
| [services/gateway/tests/test_guardrail_api.py](../services/gateway/tests/test_guardrail_api.py) | 工单并发、拦截恢复、检索及来源快照回归 |
| [docs/12-repair-m7-verification.md](12-repair-m7-verification.md) | 本验证与差异清单 |
