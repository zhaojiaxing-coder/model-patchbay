"""Low-cardinality gateway metrics and optional OpenTelemetry export."""

from __future__ import annotations

import os
from threading import Lock

from prometheus_client import CollectorRegistry, Counter, Histogram, make_asgi_app

registry = CollectorRegistry()
HTTP_REQUESTS = Counter(
    "gateway_http_requests_total", "Gateway HTTP requests", ("route", "status"), registry=registry
)
HTTP_DURATION = Histogram(
    "gateway_http_request_duration_seconds", "Gateway HTTP duration", ("route",),
    registry=registry,
)
PROVIDER_CALLS = Counter(
    "gateway_provider_calls_total", "Provider call results", ("provider", "model", "result"),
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
