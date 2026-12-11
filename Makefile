.PHONY: pg-start pg-stop gateway-install gateway-test gateway-lint gateway-run

pg-start:
	./scripts/dev-postgres.sh start

pg-stop:
	./scripts/dev-postgres.sh stop

gateway-install:
	cd services/gateway && python3 -m venv .venv && .venv/bin/pip install -e ".[dev]"

gateway-test:
	cd services/gateway && .venv/bin/pytest -q

gateway-lint:
	cd services/gateway && .venv/bin/ruff check app tests

gateway-run:
	cd services/gateway && .venv/bin/uvicorn app.main:create_app --factory --reload --port 8000
