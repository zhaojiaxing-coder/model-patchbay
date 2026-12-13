# 八项迭代改动索引

以 38f4e87 为起点，按用途列出本次迭代涉及的文件。记录的是提交时的路径，后续重构可能移动文件。复跑方法见[验收说明](README.md)。

## 容器、指标采集与复跑脚本

- `.gitignore`
- `docker-compose.middleware.yml`
- `observability/alerts.yml`
- `observability/dashboard-provider.yml`
- `observability/dashboards/patchbay.json`
- `observability/grafana-datasources.yaml`
- `observability/otel-collector.yaml`
- `observability/prometheus.yml`
- `observability/tempo.yaml`
- `scripts/demo-gateway.py`
- `scripts/evaluation-drill.py`
- `scripts/knowledge-drill.py`
- `scripts/middleware.sh`
- `scripts/retrieval-report.py`
- `scripts/telemetry-drill.py`

## 需求、计划、运行说明与验证材料

- `README.md`
- `docs/00-requirements.md`
- `docs/01-architecture.md`
- `docs/15-code-structure.md`
- `docs/16-iteration-plan.md`
- `docs/evidence/README.md`
- `docs/evidence/changes.md`
- `docs/evidence/desktop/1280-cancelled.png`
- `docs/evidence/desktop/1280-chat.png`
- `docs/evidence/desktop/1280-fallback.png`
- `docs/evidence/desktop/1280-interrupted.png`
- `docs/evidence/desktop/1280-jobs.png`
- `docs/evidence/desktop/1280-search.png`
- `docs/evidence/desktop/1280-strategy.png`
- `docs/evidence/desktop/1280-trace.png`
- `docs/evidence/desktop/1280.webm`
- `docs/evidence/desktop/1440-cancelled.png`
- `docs/evidence/desktop/1440-chat.png`
- `docs/evidence/desktop/1440-fallback.png`
- `docs/evidence/desktop/1440-interrupted.png`
- `docs/evidence/desktop/1440-jobs.png`
- `docs/evidence/desktop/1440-search.png`
- `docs/evidence/desktop/1440-strategy.png`
- `docs/evidence/desktop/1440-trace.png`
- `docs/evidence/desktop/1440.webm`
- `docs/evidence/faults.md`
- `docs/evidence/queries.tsv`
- `docs/evidence/retrieval.json`
- `docs/evidence/routing.json`
- `docs/evidence/worker-crashes.json`

## 桌面网页、API 类型及浏览器验收

- `frontend/.gitignore`
- `frontend/e2e/demo.mjs`
- `frontend/package-lock.json`
- `frontend/package.json`
- `frontend/src/App.tsx`
- `frontend/src/api/client.ts`
- `frontend/src/pages/ChatPage.test.tsx`
- `frontend/src/pages/ChatPage.tsx`
- `frontend/src/pages/Experiments.test.tsx`
- `frontend/src/pages/Experiments.tsx`
- `frontend/src/pages/GatewayPage.tsx`
- `frontend/src/styles.css`
- `frontend/src/types.ts`
- `frontend/src/vite-env.d.ts`

## Java 任务平台、迁移、知识库与集成断言

- `services/business/README.md`
- `services/business/pom.xml`
- `services/business/src/main/java/com/modelpatchbay/business/BusinessApplication.java`
- `services/business/src/main/java/com/modelpatchbay/business/conversation/application/SessionService.java`
- `services/business/src/main/java/com/modelpatchbay/business/conversation/contract/CreateSessionRequest.java`
- `services/business/src/main/java/com/modelpatchbay/business/conversation/persistence/SessionMapper.java`
- `services/business/src/main/java/com/modelpatchbay/business/conversation/persistence/TurnMapper.java`
- `services/business/src/main/java/com/modelpatchbay/business/conversation/web/SessionController.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationCatalog.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationClaims.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationController.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationMetrics.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationOutboxRelay.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/EvaluationService.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/ReplayKnowledge.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/WorkerController.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/contract/CreateEvaluationRequest.java`
- `services/business/src/main/java/com/modelpatchbay/business/evaluation/contract/EvaluationView.java`
- `services/business/src/main/java/com/modelpatchbay/business/faq/FaqService.java`
- `services/business/src/main/java/com/modelpatchbay/business/faq/Knowledge.java`
- `services/business/src/main/java/com/modelpatchbay/business/faq/KnowledgeConsumer.java`
- `services/business/src/main/java/com/modelpatchbay/business/faq/KnowledgeController.java`
- `services/business/src/main/java/com/modelpatchbay/business/gateway/GatewayException.java`
- `services/business/src/main/java/com/modelpatchbay/business/web/GlobalExceptionHandler.java`
- `services/business/src/main/resources/application.yml`
- `services/business/src/main/resources/db/migration/V4__session_creation_identity.sql`
- `services/business/src/main/resources/db/migration/V5__evaluation_jobs_and_outbox.sql`
- `services/business/src/main/resources/db/migration/V6__evaluation_delivery.sql`
- `services/business/src/main/resources/db/migration/V7__knowledge_versions.sql`
- `services/business/src/test/java/com/modelpatchbay/business/ArchitectureTest.java`
- `services/business/src/test/java/com/modelpatchbay/business/conversation/GuardrailRecoveryTest.java`
- `services/business/src/test/java/com/modelpatchbay/business/evaluation/EvaluationTest.java`
- `services/business/src/test/java/com/modelpatchbay/business/evaluation/ReplayKnowledgeTest.java`
- `services/business/src/test/java/com/modelpatchbay/business/faq/KnowledgeTest.java`
- `services/business/src/test/java/com/modelpatchbay/business/faq/VectorTest.java`
- `services/business/src/test/resources/evaluation.json`

## Python 网关、账本、Worker、选模与回归断言

- `services/gateway/README.md`
- `services/gateway/app/enums.py`
- `services/gateway/app/execution/completion.py`
- `services/gateway/app/execution/streaming/engine.py`
- `services/gateway/app/ledger/schema.py`
- `services/gateway/app/ledger/store.py`
- `services/gateway/app/ledger/traces.py`
- `services/gateway/app/main.py`
- `services/gateway/app/providers/base.py`
- `services/gateway/app/providers/openai_compat.py`
- `services/gateway/app/resilience.py`
- `services/gateway/app/routing/attempts.py`
- `services/gateway/app/routing/router.py`
- `services/gateway/app/schemas.py`
- `services/gateway/app/telemetry.py`
- `services/gateway/eval/README.md`
- `services/gateway/eval/business.py`
- `services/gateway/eval/catalog.py`
- `services/gateway/eval/identity.py`
- `services/gateway/eval/matrix.py`
- `services/gateway/eval/run.py`
- `services/gateway/eval/runner.py`
- `services/gateway/eval/scorer.py`
- `services/gateway/eval/worker.py`
- `services/gateway/pyproject.toml`
- `services/gateway/tests/test_api.py`
- `services/gateway/tests/test_architecture.py`
- `services/gateway/tests/test_atomic_completion.py`
- `services/gateway/tests/test_business_eval.py`
- `services/gateway/tests/test_distributed_admission.py`
- `services/gateway/tests/test_eval.py`
- `services/gateway/tests/test_replay_knowledge.py`
- `services/gateway/tests/test_resilience.py`
- `services/gateway/tests/test_stream_telemetry.py`
