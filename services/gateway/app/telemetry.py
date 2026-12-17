"""Low-cardinality gateway metrics and optional OpenTelemetry export."""

from __future__ import annotations

import os
import time
from collections.abc import Awaitable, Callable
from threading import Lock

from opentelemetry.propagate import extract
from prometheus_client import CollectorRegistry, Counter, Gauge, Histogram, make_asgi_app
from starlette.requests import Request
from starlette.responses import Response

registry = CollectorRegistry()
HTTP_REQUESTS = Counter(
    "gateway_http_requests_total", "Gateway HTTP requests", ("route", "status"), registry=registry
)
HTTP_DURATION = Histogram(
    "gateway_http_request_duration_seconds",
    "Gateway HTTP duration",
    ("route",),
    registry=registry,
)
PROVIDER_CALLS = Counter(
    "gateway_provider_calls_total",
    "Provider call results",
    ("provider", "model", "result"),
    registry=registry,
)
FIRST_TOKEN_LATENCY = Histogram(
    "gateway_first_token_latency_seconds",
    "Time from stream start to first visible token",
    ("provider", "model"),
    registry=registry,
)

_lock = Lock()
_tracer = None


def tracer():
    global _tracer
    if _tracer is not None:
        return _tracer
    with _lock:
        if _tracer is None:
            from opentelemetry import trace

            endpoint = os.getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT")
            if not endpoint:
                endpoint = os.getenv("OTEL_EXPORTER_OTLP_ENDPOINT")
                if endpoint and not endpoint.rstrip("/").endswith("/v1/traces"):
                    endpoint = endpoint.rstrip("/") + "/v1/traces"
            if endpoint:
                from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
                from opentelemetry.sdk.resources import Resource
                from opentelemetry.sdk.trace import TracerProvider
                from opentelemetry.sdk.trace.export import BatchSpanProcessor

                provider = TracerProvider(
                    resource=Resource.create({"service.name": "model-patchbay-gateway"})
                )
                provider.add_span_processor(
                    BatchSpanProcessor(OTLPSpanExporter(endpoint=endpoint, timeout=1))
                )
                trace.set_tracer_provider(provider)
            _tracer = trace.get_tracer("model-patchbay.gateway")
    return _tracer


def metrics_app():
    return make_asgi_app(registry=registry)


POOL_WAIT = Histogram(
    "gateway_pool_wait_seconds", "Time to acquire a ledger connection", registry=registry
)
LOCK_WAIT = Histogram(
    "gateway_budget_lock_seconds", "Budget row lock including SQL round trip", registry=registry
)
UPSTREAM_FIRST = Histogram(
    "gateway_upstream_first_seconds",
    "First visible provider output",
    ("provider",),
    registry=registry,
)
STREAM_END = Counter(
    "gateway_stream_end_total", "Stream terminal state", ("state",), registry=registry
)

LEDGER_TOTAL = Gauge(
    "gateway_ledger_micros", "Ledger totals, settled includes overage", ("kind",), registry=registry
)
UNKNOWN_COUNT = Gauge("gateway_unknown_count", "Unknown attempts", registry=registry)
UNKNOWN_AGE = Gauge("gateway_unknown_oldest_seconds", "Oldest unknown age", registry=registry)


async def observe_http(
    request: Request, call_next: Callable[[Request], Awaitable[Response]]
) -> Response:
    path = request.url.path
    if path == "/v1/chat/completions":
        route_name = "chat_completions"
    elif path.startswith("/v1/traces/"):
        route_name = "trace_lookup"
    elif path == "/v1/balance":
        route_name = "balance"
    else:
        route_name = "other"
    started = time.perf_counter()
    with tracer().start_as_current_span(
        "gateway.http", context=extract(request.headers), attributes={"http.route": route_name}
    ) as span:
        try:
            response = await call_next(request)
        except Exception:
            HTTP_REQUESTS.labels(route_name, "500").inc()
            HTTP_DURATION.labels(route_name).observe(time.perf_counter() - started)
            span.set_attribute("http.response.status_code", 500)
            raise
        status = str(response.status_code)
        span.set_attribute("http.response.status_code", response.status_code)
        HTTP_REQUESTS.labels(route_name, status).inc()
        HTTP_DURATION.labels(route_name).observe(time.perf_counter() - started)
        return response
