from __future__ import annotations

import asyncio
import json
import logging
import os
from contextlib import closing
from typing import Any
from uuid import UUID

import aio_pika
import httpx
from aio_pika.abc import AbstractIncomingMessage
from opentelemetry import propagate

from app.config import settings
from app.ledger import Ledger
from app.ledger.money import to_micros
from app.main import build_providers, create_app
from app.providers import FakeProvider
from app.telemetry import tracer as get_tracer

from .business import BusinessRunner, ObservedTurn, business_metrics
from .catalog import DATA, catalog
from .identity import digest
from .policy import build_policy
from .run import load_conversations
from .runner import EvalRunner, TurnResult
from .scorer import score

LOG = logging.getLogger(__name__)
API = os.getenv("EVAL_API", "http://127.0.0.1:8080")


class StopRun(Exception):
    def __init__(self, code: str, request: str | None = None, retryable: bool = False):
        super().__init__(code)
        self.failure = {"error": code, "request": request, "retryable": retryable}


async def api(client: httpx.AsyncClient, path: str, operation: str, **body: Any) -> dict:
    headers: dict[str, str] = {}
    propagate.inject(headers)
    response = await client.post(path + operation, json=body, headers=headers)
    response.raise_for_status()
    return response.json()


class Run:
    def __init__(self, client: httpx.AsyncClient, path: str, job: dict):
        self.client = client
        self.path = path
        self.job = job
        self.cancelled = asyncio.Event()

    async def owner(self) -> None:
        result = await api(self.client, self.path, "heartbeat", token=self.job["token"])
        if result.get("status") != "RUNNING":
            raise StopRun("cancelled")

    async def heartbeat(self) -> None:
        try:
            while True:
                await asyncio.sleep(15)
                try:
                    await self.owner()
                except (StopRun, httpx.HTTPError):
                    self.cancelled.set()
                    return
        except asyncio.CancelledError:
            return

    async def save_turn(self, sample: Any, turn: TurnResult) -> None:
        await self.owner()
        business = isinstance(turn, ObservedTurn)
        if turn.error:
            code = turn.error
            retry = code in {
                "reconciliation_required",
                "http_429",
                "http_502",
                "http_503",
                "http_504",
                "ConnectError",
                "ReadError",
                "ReadTimeout",
            }
            raise StopRun(code, turn.request_id, retry)
        trace_status = turn.trace_status
        if not business and trace_status is None:
            raise StopRun("missing_trace", turn.request_id, True)
        known = turn.cost_known if business else trace_status == "ok"
        replay = self.job["claim_no"] > 1
        observation = {
            "conversation": sample.conversation_id,
            "turn": turn.turn_id,
            "action": turn.predicted_action.value,
            "session": turn.session_id,
            "request": turn.request_id,
            "trace": trace_status,
            "sources": turn.source_ids if business else [],
            "ticket": turn.ticket_id if business else None,
            "handoff": turn.handoff_state if business else "none",
            "micros": to_micros(turn.cost) if known else None,
            "latency": None if replay else turn.latency_ms,
            "replayMs": turn.latency_ms if replay else None,
            "businessTrace": turn.business_trace_id if business else None,
            "reason": turn.reason if business else turn.route_reason,
            "expected": turn.expected_action.value if turn.expected_action else None,
            "evidenceHit": turn.evidence_hit if business else None,
            "tickets": turn.ticket_count if business else 0,
            "traceStatus": trace_status,
        }
        await api(
            self.client, self.path, "progress", token=self.job["token"], observation=observation
        )

    async def check_knowledge(self) -> None:
        response = await self.client.get("/api/evaluations/replay-input")
        response.raise_for_status()
        frozen = self.job["config"].get("knowledge")
        if not frozen or response.json().get("data") != frozen:
            raise StopRun("knowledge_changed")

    async def before_business_turn(self) -> None:
        await self.owner()
        await self.check_knowledge()

    async def execute(self) -> dict:
        config = self.job["config"]
        kind = self.job["type"]
        current = await asyncio.to_thread(catalog)
        if config["runtime"] != current[kind] or config["manifest"] != current[config["dataset"]]:
            raise StopRun("frozen_input_changed")
        samples = load_conversations(
            DATA[config["dataset"]], None if config["split"] == "all" else config["split"]
        )
        options = {
            "run_id": self.job["run_id"],
            "before_turn": self.owner,
            "on_turn": self.save_turn,
        }
        if kind == "gateway_compare":
            with closing(Ledger(settings.database_url)) as ledger:
                await asyncio.to_thread(ledger.recover_orphans)
                providers = build_providers()
                gateway_app = create_app(ledger=ledger, providers=providers, eval_mode=True)
                headers: dict[str, str] = {}
                propagate.inject(headers)
                runner = EvalRunner(
                    app=gateway_app,
                    trace_headers=headers,
                    ledger=ledger,
                    policy=build_policy("rule"),
                    profile=config["profile"],
                    budget=config["budget"],
                    max_output_tokens=config["max_output_tokens"],
                    **options,
                )
                try:
                    results = await runner.run(samples)
                finally:
                    await gateway_app.state.resilience.close()
                scopes = [
                    "eval_" + digest("gateway", self.job["run_id"], sample.conversation_id)
                    for sample in samples
                ]
                reserved = await asyncio.to_thread(ledger.reserved_total, scopes)
            metrics = score(results)
            mode = (
                "fake" if all(isinstance(p, FakeProvider) for p in providers.values()) else "real"
            )
            metrics["provider_mode"] = mode
            metrics["reserved_micros"] = reserved
        elif kind == "business_replay":
            headers: dict[str, str] = {}
            propagate.inject(headers)
            async with httpx.AsyncClient(
                base_url=API, timeout=90, trust_env=False, headers=headers
            ) as session:
                options["before_turn"] = self.before_business_turn
                results = await BusinessRunner(session, **options).run(samples)
                await self.check_knowledge()
            metrics = business_metrics(results)
            quality = "fail" if metrics["regression_failed"] else "pass"
        else:
            raise StopRun("unknown_job_type")
        return {
            "quality_gate": quality if kind == "business_replay" else "unavailable",
            "n_conversations": metrics["n_conversations"],
            "n_turns": metrics["n_turns"],
            "accuracy": metrics["accuracy"],
            "turn_accuracy": metrics["turn_accuracy"],
            "confusion": metrics["confusion"],
            "provider_mode": metrics.get("provider_mode", "server_configured"),
            "reserved_micros": metrics.get("reserved_micros"),
            "field_f1": metrics.get("field_f1"),
            "evidence_hits": metrics.get("evidence_hits"),
            "evidence_support": metrics.get("evidence_support"),
            "skipped_turns": metrics.get("skipped_turns"),
            "ticket_missed": metrics["ticket_missed"],
            "ticket_false": metrics["ticket_false"],
            "handoff_missed": metrics["handoff_missed"],
            "handoff_false": metrics["handoff_false"],
        }

    async def run(self) -> None:
        beat = asyncio.create_task(self.heartbeat())
        try:
            report = await self.execute()
            await api(self.client, self.path, "complete", token=self.job["token"], report=report)
        except StopRun as failure:
            await api(self.client, self.path, "fail", token=self.job["token"], **failure.failure)
        except httpx.HTTPError:
            LOG.exception("eval task business or gateway API call failed")
            await api(
                self.client,
                self.path,
                "fail",
                token=self.job["token"],
                error="worker_http_error",
                retryable=True,
            )
        except (KeyError, ValueError, FileNotFoundError, SystemExit):
            LOG.exception("eval task input validation failed")
            await api(
                self.client,
                self.path,
                "fail",
                token=self.job["token"],
                error="invalid_input",
                retryable=False,
            )
        except Exception as exc:
            LOG.warning("eval task failed with %s", type(exc).__name__)
            await api(
                self.client,
                self.path,
                "fail",
                token=self.job["token"],
                error="evaluation_error",
                retryable=True,
            )
        finally:
            beat.cancel()
            await asyncio.gather(beat, return_exceptions=True)


async def process(message: AbstractIncomingMessage, client: httpx.AsyncClient) -> None:
    try:
        event = json.loads(message.body)
        if (
            not isinstance(event, dict)
            or not {"event_id", "job_id", "generation", "contract_version"}.issubset(event)
            or set(event)
            - {"event_id", "job_id", "generation", "contract_version", "traceparent", "tracestate"}
            or any(
                not isinstance(event.get(key, ""), str) or len(event.get(key, "")) > 512
                for key in ("traceparent", "tracestate")
            )
            or type(event["contract_version"]) is not int
            or event["contract_version"] != 1
            or type(event["generation"]) is not int
            or event["generation"] < 0
            or any(
                not isinstance(event[key], str) or str(UUID(event[key])) != event[key]
                for key in ("event_id", "job_id")
            )
        ):
            raise ValueError
    except (ValueError, TypeError):
        await message.reject(requeue=False)
        return
    path = f"/internal/evaluations/{event['job_id']}/"
    carrier = {key: event[key] for key in ("traceparent", "tracestate") if event.get(key)}
    parent = propagate.extract(carrier)
    with get_tracer().start_as_current_span(
        "evaluation.run",
        context=parent,
        attributes={"evaluation.job.type": event.get("type", "async")},
    ):
        claim = await api(client, path, "claim", **event)
        if claim["claimed"]:
            job = claim["job"]
            job = {
                "token": job["token"],
                "claim_no": job["number"],
                "run_id": job["runId"],
                "type": job["type"],
                "config": job["config"],
            }
            await Run(client, path, job).run()
    await message.ack()


async def main() -> None:
    get_tracer()
    token = os.environ["EVAL_WORKER_TOKEN"]
    password = os.environ["EVAL_PASSWORD"]
    async with httpx.AsyncClient(
        base_url=API, timeout=15, headers={"X-Worker-Token": token}, trust_env=False
    ) as client:
        while True:
            try:
                async with await aio_pika.connect(
                    host=os.getenv("EVAL_MQ_HOST", "127.0.0.1"),
                    port=int(os.getenv("EVAL_MQ_PORT", "5673")),
                    virtualhost="patchbay",
                    login="patchbay",
                    password=password,
                    timeout=5,
                ) as connection:
                    channel = await connection.channel()
                    await channel.set_qos(prefetch_count=1)
                    queue = await channel.declare_queue(
                        "evaluation.tasks.v1",
                        durable=True,
                        arguments={"x-dead-letter-exchange": "model-patchbay.tasks.dlx"},
                    )
                    async with queue.iterator() as iterator:
                        async for message in iterator:
                            await process(message, client)
            except Exception as exc:
                LOG.warning("worker broker loop ended: %s", type(exc).__name__)
                await asyncio.sleep(3)


if __name__ == "__main__":
    asyncio.run(main())
