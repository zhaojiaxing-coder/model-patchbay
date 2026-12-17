.PHONY: pg-start pg-stop gateway-install gateway-test gateway-lint gateway-run

pg-start:
	./scripts/dev-postgres.sh start

pg-stop:
	./scripts/dev-postgres.sh stop

gateway-install:
	cd services/gateway && python3 -m venv .venv && .venv/bin/pip install -e ".[dev,worker]"

gateway-test:
	cd services/gateway && .venv/bin/pytest -q

gateway-lint:
	cd services/gateway && .venv/bin/ruff check app tests

gateway-run:
	cd services/gateway && .venv/bin/uvicorn app.main:create_app --factory --reload --port 8000

.PHONY: backend-test business-test

# Require the integration suites before running both services concurrently.
backend-test:
	@: "$${BUSINESS_TEST_DB_URL:?set the dedicated business test database}" \
	   "$${KB_TEST_URL:?set the dedicated pgvector test database}" \
	   "$${GATEWAY_TEST_DATABASE_URL:?set the dedicated gateway test database}" \
	   "$${OUTBOUND_TEST_REDIS_URL:?set the test Redis URL}"
	@$(MAKE) -j2 business-test gateway-test

business-test:
	cd services/business && mvn -q test
