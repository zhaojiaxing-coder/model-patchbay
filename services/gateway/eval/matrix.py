"""Run independent paired simulations. This command never selects a paid provider."""

import asyncio
import json
import random
from contextlib import closing
from pathlib import Path
from statistics import mean, stdev

from app.config import settings
from app.ledger import Ledger
from app.ledger.money import to_micros
from app.main import build_providers, create_app
from app.providers import FakeProvider
from app.routing.router import PROFILES

from .catalog import DATA, catalog
from .identity import digest
from .policy import RulePolicy
from .run import load_conversations
from .runner import EvalRunner


def paired_interval(deltas: list[float]) -> list[float]:
    rng = random.Random(42)
    boot = sorted(mean(rng.choices(deltas, k=len(deltas))) for _ in range(2000))
    return [round(boot[i], 2) for i in (49, 1949)]


async def simulate() -> dict:
    providers = build_providers()
    if not all(isinstance(p, FakeProvider) for p in providers.values()):
        raise ValueError("Simulation requires FakeProvider for both tiers")
    samples = load_conversations(DATA["seed"], "holdout")
    manifest = catalog()
    planned = sum(len(s.user_turns) for s in samples)
    runs = {}
    with closing(Ledger(settings.database_url)) as ledger:
        app = create_app(ledger=ledger, providers=providers, eval_mode=True)
        try:
            for profile in PROFILES:
                group = []
                for _ in range(3):
                    runner = EvalRunner(
                        app=app, ledger=ledger, policy=RulePolicy(), profile=profile
                    )
                    results = await runner.run(samples)
                    turns = [t for r in results for t in r.turns]
                    errors = [t.request_id for t in turns if t.error or t.trace_status != "ok"]
                    scopes = [
                        "eval_" + digest("gateway", runner.run_id, s.conversation_id)
                        for s in samples
                    ]
                    with ledger.pool.connection() as conn:
                        costs = conn.execute(
                            """
                            SELECT coalesce(sum(settled_micros),0)::bigint AS actual,
                            coalesce(sum(overage_micros),0)::bigint AS overage,
                            count(*) FILTER (WHERE status='UNKNOWN') AS unknown,
                            count(*) AS attempts FROM attempts WHERE scope=ANY(%s)
                            """,
                            (scopes,),
                        ).fetchone()
                    reserved = ledger.reserved_total(scopes)
                    total = sum(to_micros(t.cost) for t in turns)
                    complete = (
                        not errors
                        and len(turns) == planned
                        and not reserved
                        and costs["actual"] == total
                    )
                    group.append(
                        dict(
                            run=runner.run_id,
                            complete=complete,
                            errors=errors,
                            executed=len(turns),
                            reserved=reserved,
                            **costs,
                            strong=sum(t.tier == "strong" for t in turns),
                            mismatches=[
                                r.conversation_id
                                for r in results
                                if r.predicted_label != r.expected_label
                            ],
                            by_conversation={
                                r.conversation_id: sum(to_micros(t.cost) for t in r.turns)
                                for r in results
                            },
                        )
                    )
                runs[profile] = group
        finally:
            await app.state.resilience.close()
    stats = {}
    for name, group in runs.items():
        if not all(r["complete"] for r in group + runs["rule"]):
            stats[name] = None
            continue
        totals = [r["actual"] for r in group]
        diff = [
            mean(
                b["by_conversation"][s.conversation_id] - r["by_conversation"][s.conversation_id]
                for b, r in zip(runs["rule"], group, strict=True)
            )
            for s in samples
        ]
        stats[name] = dict(
            mean_micros=mean(totals),
            sd=stdev(totals),
            strong_calls=mean(r["strong"] for r in group),
            paired_mean_reduction_per_conversation=mean(diff),
            paired_interval95=paired_interval(diff),
        )
    return dict(
        provider="fake",
        quality="unavailable",
        decision="retain_static",
        split="holdout",
        conversations=len(samples),
        planned_turns=planned,
        manifest=manifest["seed"],
        runtime=manifest["gateway_compare"],
        summary=stats,
        runs=runs,
    )


if __name__ == "__main__":
    Path("eval/reports").mkdir(exist_ok=True)
    Path("eval/reports/matrix.json").write_text(
        json.dumps(asyncio.run(simulate()), ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
