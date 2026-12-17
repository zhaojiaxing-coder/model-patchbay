"""Privacy-safe evidence export and blind-review schemas for routing optimization."""

from __future__ import annotations

import asyncio
import hashlib
import json
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictInt, field_validator

from app.ledger.money import to_micros
from app.routing.router import PROFILES

from . import remote
from .identity import digest, validate_samples
from .policy import RulePolicy
from .runner import ConversationResult, EvalRunner
from .schema import Action, Conversation

EVIDENCE_SCHEMA_VERSION = "p5_eval_evidence_v1"
BLIND_REVIEW_SCHEMA_VERSION = "p5_blind_review_v1"

SUPPORTED_PROFILES: tuple[str, ...] = PROFILES

INDEPENDENT_LABEL_SOURCES: frozenset[str] = frozenset(
    {
        "human_blind_review",
        "independent_human",
        "human_annotation",
        "dual_human_adjudicated",
    }
)

POLICY_HOMOLOGOUS_LABEL_SOURCES: frozenset[str] = frozenset(
    {
        "manual_seed",
        "policy",
        "rule_policy",
        "self_eval",
        "synthetic_auto",
    }
)

FORBIDDEN_SENSITIVE_KEYS: frozenset[str] = frozenset(
    {
        "text",
        "prompt_text",
        "user_text",
        "assistant_text",
        "response",
        "response_text",
        "messages",
        "content",
        "api_key",
        "apikey",
        "token",
        "eval_token",
        "secret",
        "password",
        "authorization",
    }
)


def assert_no_sensitive_fields(payload: Any, path: str = "$") -> None:
    """Reject raw message text, prompts, responses, or credentials in evidence inputs/outputs."""
    if isinstance(payload, dict):
        for key, value in payload.items():
            key_str = str(key)
            if key_str.lower() in FORBIDDEN_SENSITIVE_KEYS:
                raise ValueError(f"forbidden sensitive field at {path}.{key_str}")
            assert_no_sensitive_fields(value, f"{path}.{key_str}")
    elif isinstance(payload, list):
        for idx, item in enumerate(payload):
            assert_no_sensitive_fields(item, f"{path}[{idx}]")


def _hash_if_url(value: Any) -> Any:
    if isinstance(value, str) and "://" in value:
        return hashlib.sha256(value.encode("utf-8")).hexdigest()
    return value


def sanitize_runtime(
    runtime: dict[str, Any],
    *,
    max_output_tokens: int | None = None,
) -> dict[str, Any]:
    """Keep only non-secret gateway configuration fields needed for comparability checks."""
    models_out: dict[str, Any] = {}
    raw_models = runtime.get("models")
    if isinstance(raw_models, dict):
        for tier in sorted(raw_models):
            info = raw_models[tier]
            if not isinstance(info, dict):
                continue
            tier_out: dict[str, Any] = {}
            for field in ("model", "provider", "price"):
                if field in info:
                    tier_out[field] = info[field]
            if "endpoint" in info:
                tier_out["endpoint"] = _hash_if_url(info["endpoint"])
            models_out[tier] = tier_out

    sanitized: dict[str, Any] = {}
    for key in (
        "implementation",
        "router",
        "prompt",
        "currency",
        "profiles",
        "default_profile",
        "revision",
        "executor",
    ):
        if key in runtime:
            sanitized[key] = runtime[key]
    sanitized["models"] = models_out
    if max_output_tokens is not None:
        sanitized["max_output_tokens"] = max_output_tokens
    elif "max_output_tokens" in runtime:
        sanitized["max_output_tokens"] = runtime["max_output_tokens"]
    return sanitized


def runtime_config_fingerprint(
    runtime: dict[str, Any],
    dataset_manifest: dict[str, Any] | None = None,
) -> str:
    """Compute canonical fingerprint for comparable model pool, prices, prompt, and manifest."""
    clean = sanitize_runtime(runtime)
    comparable = {
        "models": clean.get("models", {}),
        "prompt": clean.get("prompt"),
        "router": clean.get("router"),
        "revision": clean.get("revision"),
        "executor": clean.get("executor"),
        "currency": clean.get("currency"),
        "max_output_tokens": clean.get("max_output_tokens"),
        "dataset_manifest": dataset_manifest or {},
    }
    encoded = json.dumps(comparable, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


class TurnEvidence(BaseModel):
    model_config = ConfigDict(extra="forbid")

    turn_id: StrictInt = Field(ge=0)
    task: str = Field(min_length=1)
    tier: str | None = None
    route_reason: str | None = None
    request_id: str | None = None
    trace_status: str | None = None
    cost_micros: StrictInt = Field(ge=0)
    cost_known: StrictBool
    latency_ms: StrictInt = Field(ge=0)
    error: str | None = None


class ConversationEvidence(BaseModel):
    model_config = ConfigDict(extra="forbid")

    cost_micros: StrictInt = Field(ge=0)
    strong_calls: StrictInt = Field(ge=0)
    turns: list[TurnEvidence] = Field(min_length=1)


class RunRecord(BaseModel):
    model_config = ConfigDict(extra="forbid")

    run_id: str = Field(min_length=1)
    profile: str = Field(min_length=1)
    complete: StrictBool
    errors: list[str] = Field(default_factory=list)
    planned_turns: StrictInt = Field(ge=1)
    executed_turns: StrictInt = Field(ge=0)
    actual_micros: StrictInt = Field(ge=0)
    overage_micros: StrictInt = Field(ge=0)
    reserved_micros: StrictInt = Field(ge=0)
    unknown_count: StrictInt = Field(ge=0)
    attempts: StrictInt = Field(ge=0)
    strong_calls: StrictInt = Field(ge=0)
    runtime_fingerprint: str = Field(min_length=1)
    conversations: dict[str, ConversationEvidence] = Field(min_length=1)


class ConversationSpec(BaseModel):
    model_config = ConfigDict(extra="forbid")

    conversation_id: str = Field(min_length=1)
    planned_turns: StrictInt = Field(ge=1)
    source: str = ""
    source_type: str = Field(min_length=1)
    scenario: str = ""
    template_family: str = Field(min_length=1)
    label_source: str = ""


class SplitEvidence(BaseModel):
    model_config = ConfigDict(extra="forbid")

    conversations: list[ConversationSpec] = Field(min_length=1)
    runs: dict[str, list[RunRecord]] = Field(min_length=1)


class BlindAnnotation(BaseModel):
    model_config = ConfigDict(extra="forbid")

    split: Literal["dev", "holdout"]
    profile: str = Field(min_length=1)
    run_id: str = Field(min_length=1)
    conversation_id: str = Field(min_length=1)
    blind: StrictBool
    label_source: str = Field(min_length=1)
    annotator_id: str = Field(min_length=1)
    answer_correct: StrictBool | None = None
    citation_supported: StrictBool | None = None
    draft_acceptance: Literal["accept", "acceptable_with_edit", "reject"] | None = None
    expected_action: Action | None = None
    observed_action: Action | None = Field(default=None, validate_default=True)

    @field_validator("observed_action")
    @classmethod
    def _validate_action_pair(cls, v: Action | None, info: Any) -> Action | None:
        expected = info.data.get("expected_action")
        if (expected is None) != (v is None):
            raise ValueError("expected_action and observed_action must be provided together")
        return v


class BlindReviewBundle(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: Literal["p5_blind_review_v1"] = BLIND_REVIEW_SCHEMA_VERSION
    annotations: list[BlindAnnotation] = Field(min_length=1)


class EvidenceBundle(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: Literal["p5_eval_evidence_v1"] = EVIDENCE_SCHEMA_VERSION
    provider_mode: str = Field(min_length=1)
    runtime: dict[str, Any]
    dataset_manifest: dict[str, Any] = Field(default_factory=dict)
    splits: dict[str, SplitEvidence] = Field(min_length=1)
    blind_reviews: list[BlindAnnotation] | None = None


def build_run_record(
    results: list[ConversationResult],
    *,
    profile: str,
    run_id: str,
    runtime: dict[str, Any],
    totals: dict[str, Any],
    planned_turns: int | None = None,
    max_output_tokens: int | None = None,
    dataset_manifest: dict[str, Any] | None = None,
) -> RunRecord:
    """Convert EvalRunner ConversationResult/TurnResult + ledger totals into a sanitized RunRecord.

    Drops raw prompt/response text and converts turn costs to integer micros.
    """
    errors: list[str] = []
    conv_map: dict[str, ConversationEvidence] = {}
    executed_turns = 0
    total_turn_micros = 0
    strong_calls = 0

    for result in results:
        turn_evidences: list[TurnEvidence] = []
        conv_micros = 0
        conv_strong = 0
        for turn in result.turns:
            executed_turns += 1
            turn_micros = to_micros(turn.cost)
            cost_known = turn.error is None and turn.trace_status == "ok"
            if turn.error or turn.trace_status != "ok":
                errors.append(turn.request_id or f"{result.conversation_id}:turn:{turn.turn_id}")
            if turn.tier == "strong":
                strong_calls += 1
                conv_strong += 1
            conv_micros += turn_micros
            total_turn_micros += turn_micros
            turn_evidences.append(
                TurnEvidence(
                    turn_id=turn.turn_id,
                    task=turn.task,
                    tier=turn.tier,
                    route_reason=turn.route_reason,
                    request_id=turn.request_id,
                    trace_status=turn.trace_status,
                    cost_micros=turn_micros,
                    cost_known=cost_known,
                    latency_ms=int(turn.latency_ms),
                    error="turn_failed" if turn.error else None,
                )
            )
        if not turn_evidences:
            raise ValueError(f"conversation {result.conversation_id} produced zero turns")
        conv_map[result.conversation_id] = ConversationEvidence(
            cost_micros=conv_micros,
            strong_calls=conv_strong,
            turns=turn_evidences,
        )

    expected_planned = planned_turns if planned_turns is not None else executed_turns
    for key in ("actual", "overage", "reserved", "unknown", "attempts"):
        if type(totals.get(key)) is not int:
            raise ValueError(f"totals.{key} must be an integer")
    actual_micros = totals["actual"]
    overage_micros = totals["overage"]
    reserved_micros = totals["reserved"]
    unknown_count = totals["unknown"]
    attempts = totals["attempts"]

    complete = (
        not errors
        and executed_turns == expected_planned
        and reserved_micros == 0
        and unknown_count == 0
        and actual_micros == total_turn_micros
        and all(t.cost_known for c in conv_map.values() for t in c.turns)
    )
    clean_runtime = sanitize_runtime(runtime, max_output_tokens=max_output_tokens)
    fingerprint = runtime_config_fingerprint(clean_runtime, dataset_manifest)
    return RunRecord(
        run_id=run_id,
        profile=profile,
        complete=complete,
        errors=errors,
        planned_turns=expected_planned,
        executed_turns=executed_turns,
        actual_micros=actual_micros,
        overage_micros=overage_micros,
        reserved_micros=reserved_micros,
        unknown_count=unknown_count,
        attempts=attempts,
        strong_calls=strong_calls,
        runtime_fingerprint=fingerprint,
        conversations=conv_map,
    )


def build_split_evidence(
    conversations: list[Conversation],
    runs_by_profile: dict[str, list[RunRecord]],
) -> SplitEvidence:
    """Build sanitized split metadata (without prompt/response text) paired with runs."""
    validate_samples(conversations)
    specs = [
        ConversationSpec(
            conversation_id=conv.conversation_id,
            planned_turns=len(conv.user_turns),
            source=conv.source,
            source_type=conv.source_type,
            scenario=conv.scenario,
            template_family=conv.template_family,
            label_source=conv.label_source,
        )
        for conv in conversations
    ]
    return SplitEvidence(conversations=specs, runs=runs_by_profile)


TotalsFn = Callable[[dict[str, Any], list[str]], Awaitable[dict[str, Any]]]
RunnerFactory = Callable[[str], EvalRunner]


async def collect_split_evidence(
    *,
    conversations: list[Conversation],
    profiles: list[str] | tuple[str, ...],
    repeats: int = 3,
    runtime: dict[str, Any] | None = None,
    runner_factory: RunnerFactory | None = None,
    totals_fn: TotalsFn | None = None,
    budget: str = "1.00",
    max_output_tokens: int = 128,
    dataset_manifest: dict[str, Any] | None = None,
    require_real: bool = True,
) -> tuple[SplitEvidence, dict[str, Any], str]:
    """Run paired evaluations via EvalRunner + remote and export sanitized SplitEvidence.

    Never executes automatically on import; callers must invoke explicitly against a
    configured Go eval gateway (or injected test fixture).
    """
    if repeats < 3:
        raise ValueError("at least 3 independent repeats are required per profile")
    validate_samples(conversations)
    for profile in profiles:
        if profile not in SUPPORTED_PROFILES:
            raise ValueError(f"unsupported routing profile: {profile}")

    active_runtime = runtime if runtime is not None else await asyncio.to_thread(remote.runtime)
    mode = remote.provider_mode(active_runtime)
    if require_real and (
        mode != "real"
        or any(
            m.get("provider") not in {"OpenAICompatibleProvider", "OpenAICompatProvider"}
            for m in active_runtime["models"].values()
        )
    ):
        raise ValueError("real provider required for real evidence collection (got fake)")

    active_totals = totals_fn if totals_fn is not None else remote.totals
    planned_turns = sum(len(conv.user_turns) for conv in conversations)

    runs_by_profile: dict[str, list[RunRecord]] = {}
    for profile in profiles:
        group: list[RunRecord] = []
        for _ in range(repeats):
            if runner_factory is not None:
                runner = runner_factory(profile)
            else:
                runner = EvalRunner(
                    runtime=active_runtime,
                    policy=RulePolicy(),
                    profile=profile,
                    budget=budget,
                    max_output_tokens=max_output_tokens,
                )
            results = await runner.run(conversations)
            scopes = [
                f"eval_{_scope_digest(runner.run_id, conv.conversation_id)}"
                for conv in conversations
            ]
            totals = await active_totals(active_runtime, scopes)
            group.append(
                build_run_record(
                    results,
                    profile=profile,
                    run_id=runner.run_id,
                    runtime=active_runtime,
                    totals=totals,
                    planned_turns=planned_turns,
                    max_output_tokens=max_output_tokens,
                    dataset_manifest=dataset_manifest,
                )
            )
        runs_by_profile[profile] = group

    split_ev = build_split_evidence(conversations, runs_by_profile)
    clean_runtime = sanitize_runtime(active_runtime, max_output_tokens=max_output_tokens)
    return split_ev, clean_runtime, mode


def _scope_digest(run_id: str, conversation_id: str) -> str:
    return digest("gateway", run_id, conversation_id)


def save_evidence(bundle: EvidenceBundle, path: Path) -> None:
    """Persist sanitized evidence JSON after asserting zero sensitive fields."""
    payload = bundle.model_dump(mode="json")
    assert_no_sensitive_fields(payload)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


async def export_evidence(
    *,
    dev_conversations: list[Conversation],
    holdout_conversations: list[Conversation],
    dev_profiles: list[str] | tuple[str, ...],
    holdout_profiles: list[str] | tuple[str, ...],
    output_path: Path | None = None,
    repeats: int = 3,
    runtime: dict[str, Any] | None = None,
    runner_factory: RunnerFactory | None = None,
    totals_fn: TotalsFn | None = None,
    budget: str = "1.00",
    max_output_tokens: int = 128,
    dataset_manifest: dict[str, Any] | None = None,
    require_real: bool = True,
) -> EvidenceBundle:
    """Collect dev & holdout paired real-provider evidence and optionally write to disk."""
    # Validate both partitions before any upstream request. Only a digest leaves memory.
    samples = [*dev_conversations, *holdout_conversations]
    validate_samples(samples)
    for split, rows, profiles in (
        ("dev", dev_conversations, dev_profiles),
        ("holdout", holdout_conversations, holdout_profiles),
    ):
        if not rows or any(row.split != split for row in rows):
            raise ValueError(f"empty or mislabeled {split} split")
        if (
            not profiles
            or len(set(profiles)) != len(profiles)
            or set(profiles) - set(SUPPORTED_PROFILES)
        ):
            raise ValueError(f"invalid or duplicated profiles in {split}")
    if {c.template_family for c in dev_conversations} & {
        c.template_family for c in holdout_conversations
    }:
        raise ValueError("dev and holdout must not share template families")
    assert_no_sensitive_fields(dataset_manifest)
    dataset_manifest = {
        **(dataset_manifest or {}),
        "samples_sha256": digest([c.model_dump(mode="json") for c in samples]),
    }
    active_runtime = runtime if runtime is not None else await asyncio.to_thread(remote.runtime)
    dev_split, clean_runtime, mode = await collect_split_evidence(
        conversations=dev_conversations,
        profiles=dev_profiles,
        repeats=repeats,
        runtime=active_runtime,
        runner_factory=runner_factory,
        totals_fn=totals_fn,
        budget=budget,
        max_output_tokens=max_output_tokens,
        dataset_manifest=dataset_manifest,
        require_real=require_real,
    )
    holdout_split, _, _ = await collect_split_evidence(
        conversations=holdout_conversations,
        profiles=holdout_profiles,
        repeats=repeats,
        runtime=active_runtime,
        runner_factory=runner_factory,
        totals_fn=totals_fn,
        budget=budget,
        max_output_tokens=max_output_tokens,
        dataset_manifest=dataset_manifest,
        require_real=require_real,
    )
    bundle = EvidenceBundle(
        provider_mode=mode,
        runtime=clean_runtime,
        dataset_manifest=dataset_manifest or {},
        splits={"dev": dev_split, "holdout": holdout_split},
    )
    if output_path is not None:
        save_evidence(bundle, output_path)
    return bundle


def load_blind_reviews(path: Path) -> list[BlindAnnotation]:
    """Load independent human blind-review annotations from JSON bundle or JSONL."""
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise ValueError("blind review file is empty")
    if path.suffix == ".jsonl":
        annotations: list[BlindAnnotation] = []
        for idx, line in enumerate(text.splitlines(), start=1):
            stripped = line.strip()
            if not stripped:
                continue
            raw_item = json.loads(stripped)
            assert_no_sensitive_fields(raw_item, f"$.line[{idx}]")
            annotations.append(BlindAnnotation.model_validate(raw_item))
        if not annotations:
            raise ValueError("blind review JSONL contains no annotations")
        return annotations

    raw = json.loads(text)
    assert_no_sensitive_fields(raw, "$")
    if isinstance(raw, list):
        return [BlindAnnotation.model_validate(item) for item in raw]
    bundle = BlindReviewBundle.model_validate(raw)
    return bundle.annotations
