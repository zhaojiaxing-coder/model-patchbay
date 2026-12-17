# M9 无证据追问、转人工与结果恢复

用户选择“证据不足处理：无命中时明确追问/转人工，补齐普通与流式状态闭环”，随后要求多 Agent 评估并同意原生同模型并行评审。

## 多 Agent 评估

三名独立只读 Agent 分别检查状态/并发、协议/安全和前端体验；主线程核对 findings 并实施修复。它们未修改源码或运行共享数据库测试。T3 高模型委派不可用，因此此次为用户授权的原生同模型评估，不能称为 gpt-6.3-astra 高模型终审。

| 发现 | 定级与处理 |
|---|---|
| 无命中纯卡号由原422变本地追问 | P1契约收口：明确仅出站执行网关Guardrail；成对覆盖本地纯卡号零出站与命中FAQ带卡号422/同轮恢复 |
| 命中ANSWER的流式decisionReason为空 | P2，已传入完成命令和响应，测试对比普通/流式与重放 |
| 自动HANDOFF审计记为user | P2，内部actor参数区分system/user，真实数据库断言 |
| 服务端提交后done丢失，前端改文撞409 | P1，新增只读轮次查询，前端先确认终态再恢复/锁定/原文重试 |
| 本地CLARIFY仍显示回复完成 | P2，改为等待补充信息，保持原因字段类型一致 |

随后新增一名独立只读 Agent 复核修复，确认并修复两项P1恢复边界和一项P2消息问题：失败查询需返回已知卡号失败码以允许改文；PROCESSING需要原文重试入口以触发后端已有过期接管；重试需复用原消息对。新增EOF卡号失败、原文接管重试、单用户消息断言。主线程曾将send直接绑定点击事件，导致事件被误当作重试参数；TypeScript和6项DOM回归检出后已改为显式回调，最终测试通过。

未确认 P0。行锁与 claim token 对核心状态边界源码成立；回归补普通/流式交叉、同轮并发、事务失败后重试，不将缺少测试直接当已发生竞态。

## 规则与验收

第一次 FAQ 空检索 → 本地 CLARIFY/WAITING_USER；连续下一完成轮仍空 → HANDOFF/WAITING_HUMAN。命中或其他业务动作中断序列。不生成无证据答案、不调用网关、不自动建单。已有意图规则优先，明确转人工等按原流程。

终帧仅是通信状态，业务可能已经提交。只读 GET 轮次接口仅在 COMPLETED 返回原响应；失败仅透出已知 guardrail_payment_card 码，其余为null；其他状态不暴露未完成结果。恢复完成后更新消息、来源、工单、转人工、轮次。查询失败/PROCESSING 时锁定输入，可手动同步或按原文重试，活跃请求409后继续确认，过期由后端接管。FAILED/NOT_FOUND 只允许原文重试，明确卡号拒绝或恢复查询返回卡号失败码时仍允许改文。

## 验证

- Java：BUSINESS_TEST_DB_URL 指向独立 PostgreSQL，`rtk test mvn -q test`：61 tests，0 failures，0 errors，0 skipped。
- 网关：`rtk test .venv/bin/pytest -q`：89 passed，1 warning；`ruff check app tests`：All checks passed。
- 前端：`rtk test npm test`：29 passed；`rtk npm run build`：TypeScript 和 Vite 通过。
- 测试先复现新DOM断言失败，再实施恢复与状态提示；数据库注入临时约束，仅对唯一测试session拒绝handoff，finally撤销，验证写入失败无assistant/handoff残留、同文重试成功。
- guardrail回归更换为“命中FAQ＋卡号”后仍验证422、零网关Provider成本、同轮修正及旧历史不出站；另有纯卡号本地追问断言。

运行测试只使用本地模拟网关/FakeProvider，不调用真实Provider。前端DOM测试模拟EOF、Abort、PROCESSING和已提交结果，不等同真实浏览器网络断开或视觉验收。知识库无命中不代表完整置信度评估，词重合的错误资料仍可能进入ANSWER。

## 本轮路径与原因

| 路径 | 原因 |
|---|---|
| docs/00-requirements.md、docs/01-architecture.md、docs/14-m9-evidence-policy.md | 规则、出站边界、恢复协议、验收 |
| services/business/src/main/java/com/modelpatchbay/business/faq/model/FaqEvidencePolicy.java | 共享空检索决策与话术 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnTransactionService.java | TurnClaimResult 携带前一轮未命中状态 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnTransactionService.java | CompleteTurnCommand 携带决策原因 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/contract/MessageContract.java | 返回决策原因 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/contract/SessionContract.java、SessionController.java | 只读轮次结果查询 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/application/TurnTransactionServiceImpl.java | 前轮判断、新轮状态门禁、原因保存、审计主体 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/application/MessageServiceImpl.java、StreamingMessageServiceImpl.java | 单次检索、共享决策、普通/流式完成与失败处理 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/application/GatewayRequestFactory.java | 注入同次证据，不重复检索 |
| services/business/src/main/java/com/modelpatchbay/business/handoff/HandoffService.java | 审计actor内部参数 |
| services/business/src/main/java/com/modelpatchbay/business/conversation/application/SessionServiceImpl.java | 已提交轮次查询 |
| services/business/src/test/java/com/modelpatchbay/business/conversation/FaqEvidenceHttpTest.java、HandoffHttpTest.java | 状态闭环、出站边界、并发、恢复、回滚、审计回归 |
| frontend/src/types.ts、frontend/src/api/client.ts | 原因字段与轮次接口 |
| frontend/src/pages/ChatPage.tsx、ChatPage.test.tsx | 等待补充、未知终态同步、禁改文及DOM回归 |

本轮无新依赖、迁移、环境变量或权限；公共接口增加只读轮次查询及可空decisionReason。所有变更保留工作区diff，未暂存/提交/推送。其他前端、M7/M8和网关差异来自前轮，不归入本轮新增范围。`.codegraph/` 为已存在工具目录，保留。


## 发布前复核

同一客户会话中的原文重试沿用相同的网关键，不同客户会话使用相同业务键时各自独立调用。普通与流式 API 新增发票下载、更正自然问法的回归。收到确认的卡号拒绝时，页面移除待发送的旧消息并解除原文重试限制。数据库回归也覆盖工单插入冲突后的 409 和事务回滚。

发布版本的本地验证为 Java 65 项、网关 91 项、前端 30 项通过，Ruff 与 TypeScript/Vite 构建通过。
