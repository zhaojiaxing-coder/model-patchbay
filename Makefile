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
	cd services/gateway && .venv/bin/ruff check app tests eval

COMPOSE ?= $(shell if docker compose version >/dev/null 2>&1; then echo docker compose; else echo docker-compose; fi)
GATEWAY_IMAGE ?= model-patchbay-gateway:local
GO_IMAGE ?= golang:1.26-bookworm
GOPROXY ?= https://proxy.golang.org,direct
GATEWAY_COMPOSE = GATEWAY_IMAGE=$(GATEWAY_IMAGE) $(COMPOSE) -f docker-compose.gateway.yml

.PHONY: gateway-image gateway-eval gateway-stop gateway-reference gateway-go-test gateway-go-test-local gateway-go-unit

gateway-image:
	docker build --build-arg GO_IMAGE=$(GO_IMAGE) --build-arg GOPROXY=$(GOPROXY) -t $(GATEWAY_IMAGE) services/gateway/online

gateway-run: gateway-image
	$(GATEWAY_COMPOSE) up -d --wait gateway

gateway-eval: gateway-image
	@: "$${GATEWAY_EVAL_TOKEN:?set an evaluation-only token}"
	$(GATEWAY_COMPOSE) --profile eval up -d --wait evaluation

gateway-stop:
	$(GATEWAY_COMPOSE) --profile eval down

gateway-go-test-local:
	./scripts/dev-postgres.sh start
	cd services/gateway/online && GATEWAY_TEST_DATABASE_URL="$${GATEWAY_TEST_DATABASE_URL:-postgresql://zhao@127.0.0.1:55432/model_patchbay}" sh -ec 'go vet ./... && go test -race ./...'

gateway-go-unit:
	docker run --rm --network none -v "$(CURDIR)/services/gateway/online:/src:ro" -w /src \
	  -e GOPROXY=off $(GO_IMAGE) go test -race -v ./internal/routing ./internal/provider

gateway-go-test:
	@: "$${GATEWAY_TEST_DATABASE_URL:?set the dedicated gateway database URL reachable inside Docker}" \
	   "$${OUTBOUND_TEST_REDIS_URL:?set the test Redis URL reachable inside Docker}"
	docker run --rm -v "$(CURDIR)/services/gateway/online:/src:ro" -w /src \
	  -e GOPROXY=$(GOPROXY) -e GATEWAY_TEST_DATABASE_URL -e OUTBOUND_TEST_REDIS_URL \
	  $(GO_IMAGE) sh -ec 'go vet ./... && go test -race ./...'

gateway-reference:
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

.PHONY: gateway-go-bench gateway-go-profile gateway-go-load gateway-go-drill
gateway-go-bench gateway-go-profile gateway-go-load gateway-go-drill:
	@GO_IMAGE="$(GO_IMAGE)" GOPROXY="$(GOPROXY)" bash scripts/gateway-lab.sh $(@:gateway-go-%=%)
