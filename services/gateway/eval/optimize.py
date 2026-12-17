"""Offline paired routing optimizer: select on dev, verify once on holdout, never auto-apply."""

from __future__ import annotations

import argparse
import json
import random
from fractions import Fraction
from pathlib import Path
from statistics import mean, stdev
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .evidence import (
    INDEPENDENT_LABEL_SOURCES,
    POLICY_HOMOLOGOUS_LABEL_SOURCES,
    SUPPORTED_PROFILES,
    BlindAnnotation,
    EvidenceBundle,
    RunRecord,
    SplitEvidence,
    assert_no_sensitive_fields,
    load_blind_reviews,
    runtime_config_fingerprint,
    sanitize_runtime,
)
from .scorer import ESCALATION, RESOLVABLE, _p95

BASELINE_PROFILE = "rule"
REQUIRED_DEV_PROFILES: tuple[str, ...] = ("rule", "all_cheap", "all_strong")
MIN_REPEATS = 3
EXPLORATORY_THRESHOLD = 30


class OptimizationConstraints(BaseModel):
    model_config = ConfigDict(extra="forbid")

    min_repeats: int = Field(default=MIN_REPEATS, ge=MIN_REPEATS)
    min_answer_accuracy: float = Field(default=0.80, ge=0.0, le=1.0)
    min_citation_support: float = Field(default=0.80, ge=0.0, le=1.0)
    min_draft_acceptance: float = Field(default=0.70, ge=0.0, le=1.0)
    max_missed_escalation_rate: float = Field(default=0.10, ge=0.0, le=1.0)
    max_false_escalation_rate: float = Field(default=0.15, ge=0.0, le=1.0)
    max_p95_ms: int = Field(default=3000, ge=1)
    min_conversations: int = Field(default=1, ge=1)


class RateMetric(BaseModel):
    numerator: int
    denominator: int
    rate: float | None = None


class ProfileSplitMetrics(BaseModel):
    profile: str
    split: Literal["dev", "holdout"]
    repeats: int
    n_conversations: int
    planned_turns_per_run: int
    n_turns_total: int
    exploratory: bool
    actual_micros_per_run: list[int]
    total_cost_micros_sum: int
    mean_cost_micros: float
    cost_sd_micros: float
    mean_cost_per_conversation_micros: float
    strong_calls_mean: float
    paired_cost_reduction_micros_mean: float
    paired_cost_reduction_micros_ci95: list[float]
    relative_cost_savings_vs_rule: float | None
    latency_p95_ms: int
    paired_latency_diff_ms_mean: float
    paired_latency_diff_ms_ci95: list[float]
    answer_accuracy: RateMetric
    citation_support: RateMetric
    draft_acceptance: RateMetric
    handoff_missed: RateMetric
    ticket_missed: RateMetric
    false_escalation: RateMetric
    paired_answer_accuracy_diff_mean: float
    paired_answer_accuracy_diff_ci95: list[float]
    passes_constraints: bool
    constraint_failures: list[str] = Field(default_factory=list)


class OptimizationReport(BaseModel):
    schema_version: str = "p5_optimize_report_v1"
    decision: Literal["recommend_profile", "retain_static"]
    recommended_profile: str
    manual_env_recommendation: dict[str, str]
    auto_apply: Literal[False] = False
    reasons: list[str]
    exploratory: bool
    dev_selected_profile: str | None = None
    holdout_evaluated_profiles: list[str] = Field(default_factory=list)
    constraints: OptimizationConstraints
    runtime_summary: dict[str, Any] = Field(default_factory=dict)
    dev_metrics: dict[str, ProfileSplitMetrics] = Field(default_factory=dict)
    holdout_metrics: dict[str, ProfileSplitMetrics] = Field(default_factory=dict)


def _bootstrap_ci95(deltas: list[float], seed: int = 42, resamples: int = 2000) -> list[float]:
    if not deltas:
        return [0.0, 0.0]
    rng = random.Random(seed)
    boot = sorted(mean(rng.choices(deltas, k=len(deltas))) for _ in range(resamples))
    return [round(boot[49], 2), round(boot[1949], 2)]


def _is_legacy_matrix(raw: Any) -> bool:
    return (
        isinstance(raw, dict)
        and "schema_version" not in raw
        and "runs" in raw
        and "splits" not in raw
        and "provider" in raw
    )


def _retain_static(
    reasons: list[str],
    constraints: OptimizationConstraints,
    *,
    exploratory: bool = True,
    runtime_summary: dict[str, Any] | None = None,
    dev_selected_profile: str | None = None,
    holdout_evaluated_profiles: list[str] | None = None,
    dev_metrics: dict[str, ProfileSplitMetrics] | None = None,
    holdout_metrics: dict[str, ProfileSplitMetrics] | None = None,
) -> OptimizationReport:
    unique_reasons = list(dict.fromkeys(reasons))
    return OptimizationReport(
        decision="retain_static",
        recommended_profile=BASELINE_PROFILE,
        manual_env_recommendation={"ROUTING_PROFILE": BASELINE_PROFILE},
        auto_apply=False,
        reasons=unique_reasons,
        exploratory=exploratory,
        dev_selected_profile=dev_selected_profile,
        holdout_evaluated_profiles=holdout_evaluated_profiles or [],
        constraints=constraints,
        runtime_summary=runtime_summary or {},
        dev_metrics=dev_metrics or {},
        holdout_metrics=holdout_metrics or {},
    )


def _evaluate_legacy_matrix(
    raw: dict[str, Any],
    constraints: OptimizationConstraints,
    *,
    has_blind_review: bool,
) -> OptimizationReport:
    reasons: list[str] = []
    runtime = raw.get("runtime") if isinstance(raw.get("runtime"), dict) else {}
    models = runtime.get("models") if isinstance(runtime.get("models"), dict) else {}
    if raw.get("provider") == "fake" or any(
        isinstance(m, dict) and m.get("provider") == "FakeProvider" for m in models.values()
    ):
        reasons.append("fake_provider_rejected")
    if raw.get("quality") == "unavailable":
        reasons.append("quality_unavailable")
    if not has_blind_review:
        reasons.append("missing_independent_blind_review")
    if raw.get("split") != "dev":
        reasons.append("missing_dev_split")
    reasons.append("missing_latency_evidence")
    n_conv = raw.get("conversations")
    exploratory = not isinstance(n_conv, int) or n_conv < EXPLORATORY_THRESHOLD
    return _retain_static(
        reasons,
        constraints,
        exploratory=exploratory,
        runtime_summary=sanitize_runtime(runtime),
    )


def _validate_runtime(bundle: EvidenceBundle) -> list[str]:
    reasons: list[str] = []
    if bundle.provider_mode != "real":
        reasons.append("fake_provider_rejected")
    if not bundle.dataset_manifest or not all(
        bundle.runtime.get(key) for key in ("revision", "router", "prompt", "currency", "profiles")
    ):
        reasons.append("missing_runtime_or_dataset_manifest")
    models = bundle.runtime.get("models")
    if not isinstance(models, dict) or set(models.keys()) != {"cheap", "strong"}:
        reasons.append("incomplete_model_pool")
    else:
        for tier, info in models.items():
            if not isinstance(info, dict):
                reasons.append(f"invalid_model_config:{tier}")
                continue
            if info.get("provider") not in ("OpenAICompatibleProvider", "OpenAICompatProvider"):
                reasons.append("fake_provider_rejected")
            price = info.get("price")
            if (
                not info.get("model")
                or not isinstance(price, dict)
                or price.get("currency") != bundle.runtime.get("currency")
                or not all(
                    type(price.get(k)) is int and price[k] >= 0
                    for k in ("input_per_1k_micros", "output_per_1k_micros")
                )
            ):
                reasons.append(f"incomplete_model_price:{tier}")
    return reasons


def _validate_splits_disjoint(
    bundle: EvidenceBundle,
    constraints: OptimizationConstraints,
) -> list[str]:
    reasons: list[str] = []
    if "dev" not in bundle.splits:
        reasons.append("missing_dev_split")
    if "holdout" not in bundle.splits:
        reasons.append("missing_holdout_split")
    extra_splits = set(bundle.splits) - {"dev", "holdout"}
    if extra_splits:
        reasons.append(f"unsupported_splits:{','.join(sorted(extra_splits))}")
    if reasons:
        return reasons

    dev_split = bundle.splits["dev"]
    holdout_split = bundle.splits["holdout"]
    for split_name, split_ev in (("dev", dev_split), ("holdout", holdout_split)):
        if all(c.source_type.startswith("synthetic") for c in split_ev.conversations):
            reasons.append(f"synthetic_only:{split_name}")
        ids = [c.conversation_id for c in split_ev.conversations]
        if len(set(ids)) != len(ids):
            reasons.append(f"duplicate_conversation_spec:{split_name}")
        if len(split_ev.conversations) < constraints.min_conversations:
            reasons.append(f"insufficient_conversations:{split_name}")

    dev_ids = {c.conversation_id for c in dev_split.conversations}
    holdout_ids = {c.conversation_id for c in holdout_split.conversations}
    if dev_ids & holdout_ids:
        reasons.append("split_leakage_conversation_overlap")

    dev_families = {c.template_family for c in dev_split.conversations if c.template_family}
    holdout_families = {c.template_family for c in holdout_split.conversations if c.template_family}
    if dev_families & holdout_families:
        reasons.append("split_leakage_template_family_overlap")

    return reasons


def _index_blind_reviews(
    annotations: list[BlindAnnotation] | None,
    splits: dict[str, SplitEvidence],
) -> tuple[dict[tuple[str, str, str, str], BlindAnnotation], list[str]]:
    if not annotations:
        homologous = any(
            c.label_source in POLICY_HOMOLOGOUS_LABEL_SOURCES
            for s in splits.values()
            for c in s.conversations
        )
        reasons = ["missing_independent_blind_review"]
        if homologous:
            reasons.append("policy_homologous_labels_rejected")
        return {}, reasons

    reasons: list[str] = []
    index: dict[tuple[str, str, str, str], BlindAnnotation] = {}
    for ann in annotations:
        if ann.profile not in SUPPORTED_PROFILES:
            reasons.append(f"unsupported_profile_in_blind_review:{ann.profile}")
            continue
        if not ann.blind:
            reasons.append("non_blind_review_rejected")
            continue
        if (
            ann.label_source in POLICY_HOMOLOGOUS_LABEL_SOURCES
            or ann.label_source not in INDEPENDENT_LABEL_SOURCES
        ):
            reasons.append(f"policy_homologous_or_invalid_label_source:{ann.label_source}")
            continue
        key = (ann.split, ann.profile, ann.run_id, ann.conversation_id)
        if key in index:
            reasons.append(f"duplicate_blind_annotation:{ann.split}:{ann.profile}:{ann.run_id}")
            continue
        index[key] = ann
    return index, reasons


def _validate_split_runs(
    split_name: Literal["dev", "holdout"],
    split_ev: SplitEvidence,
    profiles_to_check: list[str],
    *,
    expected_fingerprint: str,
    runtime_profiles: list[str] | None,
    constraints: OptimizationConstraints,
    blind_index: dict[tuple[str, str, str, str], BlindAnnotation],
    seen_run_ids: set[str],
    seen_requests: set[str],
) -> list[str]:
    reasons: list[str] = []
    expected_turns = {c.conversation_id: c.planned_turns for c in split_ev.conversations}
    expected_conv_ids = set(expected_turns)
    total_planned_turns = sum(expected_turns.values())

    turn_keys: dict[str, list[tuple[int, str]]] = {}
    for profile in profiles_to_check:
        if profile not in SUPPORTED_PROFILES:
            reasons.append(f"unsupported_profile:{profile}")
            continue
        if runtime_profiles is not None and profile not in runtime_profiles:
            reasons.append(f"profile_not_in_runtime:{profile}")
            continue
        runs = split_ev.runs.get(profile)
        if not runs:
            reasons.append(f"missing_profile_runs:{split_name}:{profile}")
            continue
        if len(runs) < constraints.min_repeats:
            reasons.append(f"insufficient_repeats:{split_name}:{profile}")
            continue

        for run in runs:
            for cid, conv in run.conversations.items():
                keys = [(turn.turn_id, turn.task) for turn in conv.turns]
                if (
                    len({k[0] for k in keys}) != len(keys)
                    or turn_keys.setdefault(cid, keys) != keys
                ):
                    reasons.append(f"turn_alignment_mismatch:{run.run_id}:{cid}")
                for turn in conv.turns:
                    if not turn.request_id or turn.request_id in seen_requests:
                        reasons.append(f"missing_or_duplicate_request:{run.run_id}:{cid}")
                    else:
                        seen_requests.add(turn.request_id)
            reasons.extend(
                _validate_single_run(
                    split_name,
                    profile,
                    run,
                    expected_conv_ids=expected_conv_ids,
                    expected_turns=expected_turns,
                    total_planned_turns=total_planned_turns,
                    expected_fingerprint=expected_fingerprint,
                    blind_index=blind_index,
                    seen_run_ids=seen_run_ids,
                )
            )
    return reasons


def _validate_single_run(
    split_name: Literal["dev", "holdout"],
    profile: str,
    run: RunRecord,
    *,
    expected_conv_ids: set[str],
    expected_turns: dict[str, int],
    total_planned_turns: int,
    expected_fingerprint: str,
    blind_index: dict[tuple[str, str, str, str], BlindAnnotation],
    seen_run_ids: set[str],
) -> list[str]:
    reasons: list[str] = []
    if run.profile != profile:
        reasons.append(f"profile_mismatch:{run.run_id}")
    if run.run_id in seen_run_ids:
        reasons.append(f"duplicate_run_id:{run.run_id}")
    seen_run_ids.add(run.run_id)

    if run.runtime_fingerprint != expected_fingerprint:
        reasons.append(f"mismatched_runtime_or_model_pool:{run.run_id}")
    # settled_micros already includes overage. Never add the excess twice.
    if run.attempts < total_planned_turns or run.overage_micros > run.actual_micros:
        reasons.append(f"inconsistent_ledger_totals:{run.run_id}")
    if run.unknown_count > 0:
        reasons.append(f"unknown_usage_rejected:{run.run_id}")
    if run.reserved_micros > 0:
        reasons.append(f"unresolved_reserved_micros:{run.run_id}")
    if not run.complete or run.errors:
        reasons.append(f"incomplete_or_errored_run:{run.run_id}")
    if run.planned_turns != total_planned_turns or run.executed_turns != total_planned_turns:
        reasons.append(f"incomplete_turns:{run.run_id}")

    if set(run.conversations.keys()) != expected_conv_ids:
        reasons.append(f"sample_alignment_mismatch:{run.run_id}")
        return reasons

    conv_cost_sum = 0
    for cid, conv_ev in run.conversations.items():
        if len(conv_ev.turns) != expected_turns[cid]:
            reasons.append(f"sample_alignment_mismatch:{run.run_id}:{cid}")
        turn_cost_sum = sum(t.cost_micros for t in conv_ev.turns)
        if turn_cost_sum != conv_ev.cost_micros:
            reasons.append(f"cost_reconciliation_mismatch:{run.run_id}:{cid}")
        if any(
            not t.cost_known or t.error is not None or t.trace_status != "ok" for t in conv_ev.turns
        ):
            reasons.append(f"unknown_usage_or_incomplete_turn:{run.run_id}:{cid}")
        conv_cost_sum += conv_ev.cost_micros
        review = blind_index.get((split_name, profile, run.run_id, cid))
        if review is None or review.answer_correct is None:
            reasons.append(f"incomplete_blind_review_coverage:{split_name}:{profile}:{run.run_id}")

    if conv_cost_sum != run.actual_micros:
        reasons.append(f"cost_reconciliation_mismatch:{run.run_id}")
    return reasons


def _rate_metric(numerator: int, denominator: int) -> RateMetric:
    return RateMetric(
        numerator=numerator,
        denominator=denominator,
        rate=(numerator / denominator) if denominator > 0 else None,
    )


def _compute_profile_metrics(
    split_name: Literal["dev", "holdout"],
    profile: str,
    runs: list[RunRecord],
    baseline_runs: list[RunRecord],
    conv_ids: list[str],
    blind_index: dict[tuple[str, str, str, str], BlindAnnotation],
    constraints: OptimizationConstraints,
) -> ProfileSplitMetrics:
    actual_per_run = [r.actual_micros for r in runs]
    total_sum = sum(actual_per_run)
    mean_cost = float(Fraction(total_sum, len(runs)))
    baseline_mean_cost = float(
        Fraction(sum(r.actual_micros for r in baseline_runs), len(baseline_runs))
    )
    cost_sd = stdev(actual_per_run) if len(actual_per_run) > 1 else 0.0
    n_conv = len(conv_ids)
    mean_per_conv = float(Fraction(total_sum, len(runs) * n_conv))
    strong_mean = mean(r.strong_calls for r in runs)

    cost_deltas = [
        mean(b.conversations[cid].cost_micros for b in baseline_runs)
        - mean(r.conversations[cid].cost_micros for r in runs)
        for cid in conv_ids
    ]
    latencies_all = [
        t.latency_ms for r in runs for cid in conv_ids for t in r.conversations[cid].turns
    ]
    latency_deltas = [
        mean(_p95([t.latency_ms for t in r.conversations[cid].turns]) for r in runs)
        - mean(_p95([t.latency_ms for t in b.conversations[cid].turns]) for b in baseline_runs)
        for cid in conv_ids
    ]
    rel_savings = (
        (baseline_mean_cost - mean_cost) / baseline_mean_cost if baseline_mean_cost > 0 else None
    )

    anns = [blind_index[(split_name, profile, r.run_id, cid)] for r in runs for cid in conv_ids]
    base_anns_by_conv = {
        cid: [blind_index[(split_name, BASELINE_PROFILE, b.run_id, cid)] for b in baseline_runs]
        for cid in conv_ids
    }
    cand_anns_by_conv = {
        cid: [blind_index[(split_name, profile, r.run_id, cid)] for r in runs] for cid in conv_ids
    }

    ans_items = [a.answer_correct for a in anns if a.answer_correct is not None]
    cit_items = [a.citation_supported for a in anns if a.citation_supported is not None]
    draft_items = [a.draft_acceptance for a in anns if a.draft_acceptance is not None]

    answer_accuracy = _rate_metric(sum(1 for x in ans_items if x), len(ans_items))
    citation_support = _rate_metric(sum(1 for x in cit_items if x), len(cit_items))
    draft_acceptance = _rate_metric(
        sum(1 for x in draft_items if x in {"accept", "acceptable_with_edit"}),
        len(draft_items),
    )

    action_anns = [
        a for a in anns if a.expected_action is not None and a.observed_action is not None
    ]
    handoff_exp = [a for a in action_anns if a.expected_action.value == "HANDOFF"]
    ticket_exp = [a for a in action_anns if a.expected_action.value == "DRAFT_TICKET"]
    resolvable_exp = [a for a in action_anns if a.expected_action.value in RESOLVABLE]

    handoff_missed = _rate_metric(
        sum(1 for a in handoff_exp if a.observed_action.value != "HANDOFF"),
        len(handoff_exp),
    )
    ticket_missed = _rate_metric(
        sum(1 for a in ticket_exp if a.observed_action.value != "DRAFT_TICKET"),
        len(ticket_exp),
    )
    false_escalation = _rate_metric(
        sum(1 for a in resolvable_exp if a.observed_action.value in ESCALATION),
        len(resolvable_exp),
    )

    ans_deltas = [
        mean(
            1.0 if a.answer_correct else 0.0
            for a in cand_anns_by_conv[cid]
            if a.answer_correct is not None
        )
        - mean(
            1.0 if a.answer_correct else 0.0
            for a in base_anns_by_conv[cid]
            if a.answer_correct is not None
        )
        for cid in conv_ids
        if any(a.answer_correct is not None for a in cand_anns_by_conv[cid])
        and any(a.answer_correct is not None for a in base_anns_by_conv[cid])
    ]

    p95_ms = _p95(latencies_all)
    failures = _check_constraints(
        constraints=constraints,
        p95_ms=p95_ms,
        answer_accuracy=answer_accuracy,
        citation_support=citation_support,
        draft_acceptance=draft_acceptance,
        handoff_missed=handoff_missed,
        ticket_missed=ticket_missed,
        false_escalation=false_escalation,
    )

    return ProfileSplitMetrics(
        profile=profile,
        split=split_name,
        repeats=len(runs),
        n_conversations=n_conv,
        planned_turns_per_run=runs[0].planned_turns,
        n_turns_total=len(latencies_all),
        exploratory=n_conv < EXPLORATORY_THRESHOLD,
        actual_micros_per_run=actual_per_run,
        total_cost_micros_sum=total_sum,
        mean_cost_micros=round(mean_cost, 2),
        cost_sd_micros=round(cost_sd, 2),
        mean_cost_per_conversation_micros=round(mean_per_conv, 2),
        strong_calls_mean=round(strong_mean, 2),
        paired_cost_reduction_micros_mean=round(mean(cost_deltas), 2),
        paired_cost_reduction_micros_ci95=_bootstrap_ci95(cost_deltas),
        relative_cost_savings_vs_rule=round(rel_savings, 4) if rel_savings is not None else None,
        latency_p95_ms=p95_ms,
        paired_latency_diff_ms_mean=round(mean(latency_deltas), 2),
        paired_latency_diff_ms_ci95=_bootstrap_ci95(latency_deltas),
        answer_accuracy=answer_accuracy,
        citation_support=citation_support,
        draft_acceptance=draft_acceptance,
        handoff_missed=handoff_missed,
        ticket_missed=ticket_missed,
        false_escalation=false_escalation,
        paired_answer_accuracy_diff_mean=round(mean(ans_deltas), 4) if ans_deltas else 0.0,
        paired_answer_accuracy_diff_ci95=_bootstrap_ci95(ans_deltas),
        passes_constraints=not failures,
        constraint_failures=failures,
    )


def _check_constraints(
    *,
    constraints: OptimizationConstraints,
    p95_ms: int,
    answer_accuracy: RateMetric,
    citation_support: RateMetric,
    draft_acceptance: RateMetric,
    handoff_missed: RateMetric,
    ticket_missed: RateMetric,
    false_escalation: RateMetric,
) -> list[str]:
    failures: list[str] = []
    if answer_accuracy.denominator == 0 or answer_accuracy.rate is None:
        failures.append("answer_accuracy_denominator_zero")
    elif answer_accuracy.rate < constraints.min_answer_accuracy:
        failures.append(
            f"answer_accuracy<{constraints.min_answer_accuracy:.2f} ({answer_accuracy.rate:.3f})"
        )
    if citation_support.denominator > 0 and citation_support.rate is not None:
        if citation_support.rate < constraints.min_citation_support:
            failures.append(
                f"citation_support<{constraints.min_citation_support:.2f} "
                f"({citation_support.rate:.3f})"
            )
    if draft_acceptance.denominator > 0 and draft_acceptance.rate is not None:
        if draft_acceptance.rate < constraints.min_draft_acceptance:
            failures.append(
                f"draft_acceptance<{constraints.min_draft_acceptance:.2f} "
                f"({draft_acceptance.rate:.3f})"
            )
    if handoff_missed.denominator > 0 and handoff_missed.rate is not None:
        if handoff_missed.rate > constraints.max_missed_escalation_rate:
            failures.append(
                f"handoff_missed>{constraints.max_missed_escalation_rate:.2f} "
                f"({handoff_missed.rate:.3f})"
            )
    if ticket_missed.denominator > 0 and ticket_missed.rate is not None:
        if ticket_missed.rate > constraints.max_missed_escalation_rate:
            failures.append(
                f"ticket_missed>{constraints.max_missed_escalation_rate:.2f} "
                f"({ticket_missed.rate:.3f})"
            )
    if false_escalation.denominator > 0 and false_escalation.rate is not None:
        if false_escalation.rate > constraints.max_false_escalation_rate:
            failures.append(
                f"false_escalation>{constraints.max_false_escalation_rate:.2f} "
                f"({false_escalation.rate:.3f})"
            )
    if p95_ms > constraints.max_p95_ms:
        failures.append(f"latency_p95_ms>{constraints.max_p95_ms} ({p95_ms})")
    return failures


def _exact_mean_cost(runs: list[RunRecord]) -> Fraction:
    return Fraction(sum(r.actual_micros for r in runs), len(runs))


def optimize_from_payload(
    raw_evidence: Any,
    *,
    blind_annotations: list[BlindAnnotation] | None = None,
    constraints: OptimizationConstraints | None = None,
) -> OptimizationReport:
    """Evaluate routing profiles on dev, pick cheapest feasible, verify once on holdout."""
    cfg = constraints or OptimizationConstraints()
    assert_no_sensitive_fields(raw_evidence, "$")

    if _is_legacy_matrix(raw_evidence):
        return _evaluate_legacy_matrix(
            raw_evidence,
            cfg,
            has_blind_review=bool(blind_annotations),
        )

    try:
        bundle = EvidenceBundle.model_validate(raw_evidence)
    except ValidationError as exc:
        return _retain_static([f"invalid_evidence_schema:{exc.errors()[0]['msg']}"], cfg)

    runtime_summary = sanitize_runtime(bundle.runtime)
    reasons = _validate_runtime(bundle)
    reasons.extend(_validate_splits_disjoint(bundle, cfg))
    if reasons:
        return _retain_static(reasons, cfg, runtime_summary=runtime_summary)

    dev_split = bundle.splits["dev"]
    holdout_split = bundle.splits["holdout"]
    exploratory = (
        len(dev_split.conversations) < EXPLORATORY_THRESHOLD
        or len(holdout_split.conversations) < EXPLORATORY_THRESHOLD
    )

    dev_profiles = list(dev_split.runs.keys())
    missing_req = set(REQUIRED_DEV_PROFILES) - set(dev_profiles)
    if missing_req:
        return _retain_static(
            [f"missing_required_dev_profiles:{','.join(sorted(missing_req))}"],
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
        )

    annotations = blind_annotations if blind_annotations is not None else bundle.blind_reviews
    blind_index, blind_reasons = _index_blind_reviews(annotations, bundle.splits)
    if blind_reasons:
        return _retain_static(
            blind_reasons,
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
        )

    expected_fp = runtime_config_fingerprint(bundle.runtime, bundle.dataset_manifest)
    runtime_profiles = (
        bundle.runtime["profiles"] if isinstance(bundle.runtime.get("profiles"), list) else None
    )
    seen_run_ids: set[str] = set()
    seen_requests: set[str] = set()
    dev_reasons = _validate_split_runs(
        "dev",
        dev_split,
        dev_profiles,
        expected_fingerprint=expected_fp,
        runtime_profiles=runtime_profiles,
        constraints=cfg,
        blind_index=blind_index,
        seen_run_ids=seen_run_ids,
        seen_requests=seen_requests,
    )
    if dev_reasons:
        return _retain_static(
            dev_reasons,
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
        )

    dev_conv_ids = [c.conversation_id for c in dev_split.conversations]
    dev_base_runs = dev_split.runs[BASELINE_PROFILE]
    dev_metrics = {
        profile: _compute_profile_metrics(
            "dev",
            profile,
            dev_split.runs[profile],
            dev_base_runs,
            dev_conv_ids,
            blind_index,
            cfg,
        )
        for profile in dev_profiles
    }

    feasible = [p for p, m in dev_metrics.items() if m.passes_constraints]
    if not feasible:
        return _retain_static(
            ["no_feasible_candidate_on_dev"],
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
            dev_metrics=dev_metrics,
        )

    feasible.sort(
        key=lambda p: (
            _exact_mean_cost(dev_split.runs[p]),
            0 if p == BASELINE_PROFILE else 1,
            dev_metrics[p].latency_p95_ms,
            -(dev_metrics[p].answer_accuracy.rate or 0.0),
            p,
        )
    )
    selected = feasible[0]

    holdout_targets = (
        [BASELINE_PROFILE] if selected == BASELINE_PROFILE else [BASELINE_PROFILE, selected]
    )
    holdout_reasons = _validate_split_runs(
        "holdout",
        holdout_split,
        holdout_targets,
        expected_fingerprint=expected_fp,
        runtime_profiles=runtime_profiles,
        constraints=cfg,
        blind_index=blind_index,
        seen_run_ids=seen_run_ids,
        seen_requests=seen_requests,
    )
    if holdout_reasons:
        return _retain_static(
            holdout_reasons,
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
            dev_selected_profile=selected,
            holdout_evaluated_profiles=holdout_targets,
            dev_metrics=dev_metrics,
        )

    holdout_conv_ids = [c.conversation_id for c in holdout_split.conversations]
    holdout_base_runs = holdout_split.runs[BASELINE_PROFILE]
    holdout_metrics = {
        profile: _compute_profile_metrics(
            "holdout",
            profile,
            holdout_split.runs[profile],
            holdout_base_runs,
            holdout_conv_ids,
            blind_index,
            cfg,
        )
        for profile in holdout_targets
    }

    if selected == BASELINE_PROFILE:
        return _retain_static(
            ["baseline_rule_optimal_on_dev"],
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
            dev_selected_profile=selected,
            holdout_evaluated_profiles=holdout_targets,
            dev_metrics=dev_metrics,
            holdout_metrics=holdout_metrics,
        )

    holdout_sel = holdout_metrics[selected]
    if not holdout_sel.passes_constraints:
        return _retain_static(
            [f"holdout_constraint_failed:{f}" for f in holdout_sel.constraint_failures],
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
            dev_selected_profile=selected,
            holdout_evaluated_profiles=holdout_targets,
            dev_metrics=dev_metrics,
            holdout_metrics=holdout_metrics,
        )

    if (
        dev_metrics[BASELINE_PROFILE].passes_constraints
        and holdout_metrics[BASELINE_PROFILE].passes_constraints
        and _exact_mean_cost(holdout_split.runs[selected])
        >= _exact_mean_cost(holdout_split.runs[BASELINE_PROFILE])
    ):
        return _retain_static(
            ["holdout_cost_savings_not_reproduced"],
            cfg,
            exploratory=exploratory,
            runtime_summary=runtime_summary,
            dev_selected_profile=selected,
            holdout_evaluated_profiles=holdout_targets,
            dev_metrics=dev_metrics,
            holdout_metrics=holdout_metrics,
        )

    return OptimizationReport(
        decision="recommend_profile",
        recommended_profile=selected,
        manual_env_recommendation={"ROUTING_PROFILE": selected},
        auto_apply=False,
        reasons=["dev_selected_and_holdout_verified"],
        exploratory=exploratory,
        dev_selected_profile=selected,
        holdout_evaluated_profiles=holdout_targets,
        constraints=cfg,
        runtime_summary=runtime_summary,
        dev_metrics=dev_metrics,
        holdout_metrics=holdout_metrics,
    )


def _fmt_rate(metric: RateMetric) -> str:
    if metric.rate is None:
        return "n/a (0/0)"
    return f"{metric.rate:.3f} ({metric.numerator}/{metric.denominator})"


def format_markdown(report: OptimizationReport) -> str:
    lines = [
        "# P5 Routing Optimization Report",
        "",
        f"- Decision: `{report.decision}`",
        f"- Recommended `ROUTING_PROFILE`: `{report.recommended_profile}`",
        f"- Auto-apply: `{report.auto_apply}` (manual adoption required: "
        f"`export ROUTING_PROFILE={report.recommended_profile}`)",
        f"- Exploratory (`n < {EXPLORATORY_THRESHOLD}`): `{report.exploratory}`",
        f"- Reasons: `{', '.join(report.reasons)}`",
    ]
    if report.dev_selected_profile:
        lines.append(f"- Dev selected candidate: `{report.dev_selected_profile}`")
    if report.holdout_evaluated_profiles:
        lines.append(
            "- Holdout single-pass evaluated profiles: "
            f"`{', '.join(report.holdout_evaluated_profiles)}`"
        )

    sections = (
        ("Dev Paired Comparison", report.dev_metrics),
        ("Holdout Verification", report.holdout_metrics),
    )
    for title, table in sections:
        if not table:
            continue
        lines.extend(
            [
                "",
                f"## {title}",
                "",
                "| Profile | Repeats | Convs | Mean Cost (micros) | "
                "Paired Diff vs rule [95% CI] | P95 (ms) | Answer Acc | Pass |",
                "|---|---:|---:|---:|---|---:|---|---|",
            ]
        )
        for profile, m in table.items():
            ci = m.paired_cost_reduction_micros_ci95
            lines.append(
                f"| `{profile}` | {m.repeats} | {m.n_conversations} | "
                f"{m.mean_cost_micros:.2f} (sd={m.cost_sd_micros:.2f}) | "
                f"{m.paired_cost_reduction_micros_mean:.2f} [{ci[0]:.2f}, {ci[1]:.2f}] | "
                f"{m.latency_p95_ms} | {_fmt_rate(m.answer_accuracy)} | {m.passes_constraints} |"
            )

    if report.exploratory:
        lines.extend(
            [
                "",
                "> Exploratory notice: sample count < 30; do not claim statistical significance.",
            ]
        )
    lines.append("")
    return "\n".join(lines)


def optimize_files(
    *,
    evidence_path: Path,
    blind_review_path: Path | None = None,
    constraints: OptimizationConstraints | None = None,
) -> OptimizationReport:
    raw_evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
    blind_annotations = load_blind_reviews(blind_review_path) if blind_review_path else None
    return optimize_from_payload(
        raw_evidence,
        blind_annotations=blind_annotations,
        constraints=constraints,
    )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Offline routing profile optimizer (dev paired selection + holdout verification)"
        )
    )
    parser.add_argument("--evidence", required=True, type=Path, help="Evidence JSON path")
    parser.add_argument(
        "--blind-review",
        type=Path,
        default=None,
        help="Independent blind human review JSON/JSONL path",
    )
    parser.add_argument("--output", type=Path, default=None, help="Markdown output path")
    parser.add_argument("--json", action="store_true", help="Print JSON report to stdout")
    parser.add_argument("--min-repeats", type=int, default=MIN_REPEATS)
    parser.add_argument("--min-answer-accuracy", type=float, default=0.80)
    parser.add_argument("--min-citation-support", type=float, default=0.80)
    parser.add_argument("--min-draft-acceptance", type=float, default=0.70)
    parser.add_argument("--max-missed-escalation-rate", type=float, default=0.10)
    parser.add_argument("--max-false-escalation-rate", type=float, default=0.15)
    parser.add_argument("--max-p95-ms", type=int, default=3000)
    parser.add_argument("--min-conversations", type=int, default=1)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    constraints = OptimizationConstraints(
        min_repeats=args.min_repeats,
        min_answer_accuracy=args.min_answer_accuracy,
        min_citation_support=args.min_citation_support,
        min_draft_acceptance=args.min_draft_acceptance,
        max_missed_escalation_rate=args.max_missed_escalation_rate,
        max_false_escalation_rate=args.max_false_escalation_rate,
        max_p95_ms=args.max_p95_ms,
        min_conversations=args.min_conversations,
    )
    report = optimize_files(
        evidence_path=args.evidence,
        blind_review_path=args.blind_review,
        constraints=constraints,
    )
    report_dict = report.model_dump(mode="json")
    assert_no_sensitive_fields(report_dict, "$")
    markdown = format_markdown(report)

    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(markdown, encoding="utf-8")
        json_path = args.output.with_suffix(".json")
        json_path.write_text(
            json.dumps(report_dict, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )

    if args.json:
        print(json.dumps(report_dict, ensure_ascii=False, indent=2))
    else:
        print(markdown)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
