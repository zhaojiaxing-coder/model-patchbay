from __future__ import annotations

import argparse
import asyncio
import json
from pathlib import Path

from . import remote
from .identity import run_id_or_new
from .policy import build_policy
from .runner import EvalRunner
from .schema import Conversation
from .scorer import report_markdown, score


def load_conversations(dataset_dir: Path, split: str | None) -> list[Conversation]:
    conversations: list[Conversation] = []
    for path in sorted(dataset_dir.glob("*.jsonl")):
        with path.open(encoding="utf-8") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                conversation = Conversation.model_validate(json.loads(line))
                if split is None or conversation.split == split:
                    conversations.append(conversation)
    if not conversations:
        raise SystemExit(f"no conversations loaded from {dataset_dir}")
    return conversations


async def run(args: argparse.Namespace) -> None:
    conversations = load_conversations(Path(args.dataset), args.split)
    if args.limit is not None:
        conversations = conversations[: args.limit]

    run_id = run_id_or_new(args.run_id)
    print(f"run_id={run_id}", flush=True)
    runtime = await asyncio.to_thread(remote.runtime)
    provider_mode = remote.provider_mode(runtime)
    if args.profile not in runtime["profiles"]:
        raise ValueError("unsupported routing profile")
    runner = EvalRunner(
        runtime=runtime,
        policy=build_policy("rule"),
        profile=args.profile,
        run_id=run_id,
        budget=args.budget,
        max_output_tokens=args.max_output_tokens,
    )
    results = await runner.run(conversations)

    metrics = score(results)
    metrics["provider_mode"] = provider_mode
    metrics["gateway_revision"] = runtime["revision"]
    metrics["run_id"] = run_id
    metrics["execution_errors"] = [
        dict(
            conversation_id=r.conversation_id,
            turn_id=t.turn_id,
            request_id=t.request_id,
            error=t.error,
        )
        for r in results
        for t in r.turns
        if t.error
    ]
    report = report_markdown(metrics, results, provider_mode=provider_mode)
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(report, encoding="utf-8")
    metrics_output = output.with_suffix(".json")
    metrics_output.write_text(
        json.dumps(metrics, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )

    if provider_mode == "fake":
        print("WARNING: FakeProvider smoke mode; action accuracy is not model quality.")
    print(report)
    print(f"report: {output}")
    print(f"metrics: {metrics_output}")
    if metrics["execution_errors"]:
        raise SystemExit(1)


def main() -> None:
    parser = argparse.ArgumentParser(description="Model Patchbay M3 evaluation runner")
    parser.add_argument(
        "--dataset",
        default="eval/datasets/seed",
        help="directory containing *.jsonl conversations",
    )
    parser.add_argument(
        "--profile",
        default="rule",
    )
    parser.add_argument("--split", default=None, choices=[None, "dev", "holdout"])
    parser.add_argument("--limit", type=int, default=None)
    parser.add_argument("--run-id", help="resume this evaluation, default creates a new run")
    parser.add_argument("--budget", default="1.00")
    parser.add_argument("--max-output-tokens", type=int, default=128)
    parser.add_argument(
        "--output",
        default="eval/reports/report.md",
        help="markdown report path",
    )
    asyncio.run(run(parser.parse_args()))


if __name__ == "__main__":
    main()
