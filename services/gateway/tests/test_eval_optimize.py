from __future__ import annotations

import json
from copy import deepcopy
from pathlib import Path
from typing import Any

import pytest

from app.ledger.money import to_micros
from eval.evidence import (
    BlindAnnotation,
    ConversationEvidence,
    ConversationSpec,
    EvidenceBundle,
    RunRecord,
    SplitEvidence,
    TurnEvidence,
    build_run_record,
    collect_split_evidence,
    export_evidence,
    load_blind_reviews,
    runtime_config_fingerprint,
    sanitize_runtime,
    save_evidence,
)
from eval.optimize import (
    OptimizationConstraints,
    main,
    optimize_files,
    optimize_from_payload,
)
from eval.runner import ConversationResult, TurnResult
from eval.schema import Action, Conversation, Turn


def _real_runtime() -> dict[str, Any]:
    return {
        "implementation": "go",
        "router": "r-hash-v1",
        "prompt": "v1",
        "currency": "CNY",
        "revision": "rev-1",
        "profiles": [
            "rule",
            "all_cheap",
            "all_strong",
            "keyword",
            "context",
            "history",
            "multi_signal",
            "no_keyword",
            "no_history",
            "no_context",
        ],
        "default_profile": "rule",
        "models": {
            "cheap": {
                "model": "deepseek-chat",
                "provider": "OpenAICompatProvider",
                "endpoint": "https://api.example.invalid/v1",
                "price": {
                    "input_per_1k_micros": 100,
                    "output_per_1k_micros": 200,
                    "currency": "CNY",
                    "version": "v1",
                },
            },
            "strong": {
                "model": "gpt-4o",
                "provider": "OpenAICompatProvider",
                "endpoint": "https://strong.example.invalid/v1",
                "price": {
                    "input_per_1k_micros": 1000,
                    "output_per_1k_micros": 2000,
                    "currency": "CNY",
                    "version": "v1",
                },
            },
        },
    }


def _make_run(
    *,
    run_id: str,
    profile: str,
    conv_costs: dict[str, list[int]],
    conv_latencies: dict[str, list[int]],
    runtime: dict[str, Any],
    manifest: dict[str, Any],
    strong_calls_per_conv: int = 0,
) -> RunRecord:
    convs: dict[str, ConversationEvidence] = {}
    planned_turns = 0
    total_micros = 0
    total_strong = 0
    for cid, costs in conv_costs.items():
        lats = conv_latencies[cid]
        turns = []
        for idx, (cost_m, lat_ms) in enumerate(zip(costs, lats, strict=True)):
            planned_turns += 1
            total_micros += cost_m
            turns.append(
                TurnEvidence(
                    turn_id=idx,
                    task="faq_answer",
                    tier="strong" if strong_calls_per_conv else "cheap",
                    route_reason=f"v1/{profile}",
                    request_id=f"req-{run_id}-{cid}-{idx}",
                    trace_status="ok",
                    cost_micros=cost_m,
                    cost_known=True,
                    latency_ms=lat_ms,
                )
            )
        total_strong += strong_calls_per_conv
        convs[cid] = ConversationEvidence(
            cost_micros=sum(costs),
            strong_calls=strong_calls_per_conv,
            turns=turns,
        )

    return RunRecord(
        run_id=run_id,
        profile=profile,
        complete=True,
        errors=[],
        planned_turns=planned_turns,
        executed_turns=planned_turns,
        actual_micros=total_micros,
        overage_micros=0,
        reserved_micros=0,
        unknown_count=0,
        attempts=planned_turns,
        strong_calls=total_strong,
        runtime_fingerprint=runtime_config_fingerprint(runtime, manifest),
        conversations=convs,
    )


def _synthetic_dataset(
    *,
    dev_profile_costs: dict[str, dict[str, list[int]]] | None = None,
    holdout_profile_costs: dict[str, dict[str, list[int]]] | None = None,
    dev_quality: dict[str, bool] | None = None,
    holdout_quality: dict[str, bool] | None = None,
    dev_latencies: dict[str, int] | None = None,
    holdout_latencies: dict[str, int] | None = None,
) -> tuple[dict[str, Any], list[BlindAnnotation]]:
    runtime = sanitize_runtime(_real_runtime())
    manifest = {"dataset_id": "synthetic-test-v1"}
    dev_convs = [
        ConversationSpec(
            conversation_id=f"dev-{i}",
            planned_turns=2,
            source="help_center",
            source_type="real_public",
            scenario="faq",
            template_family=f"fam:dev:{i}",
            label_source="human_annotation",
        )
        for i in range(5)
    ]
    holdout_convs = [
        ConversationSpec(
            conversation_id=f"hold-{i}",
            planned_turns=2,
            source="help_center",
            source_type="real_public",
            scenario="faq",
            template_family=f"fam:hold:{i}",
            label_source="human_annotation",
        )
        for i in range(5)
    ]

    default_dev_costs = {
        "rule": {f"dev-{i}": [120, 130] for i in range(5)},
        "all_cheap": {f"dev-{i}": [50, 50] for i in range(5)},
        "all_strong": {f"dev-{i}": [500, 500] for i in range(5)},
        "multi_signal": {f"dev-{i}": [80, 90] for i in range(5)},
    }
    default_hold_costs = {
        "rule": {f"hold-{i}": [125, 135] for i in range(5)},
        "all_cheap": {f"hold-{i}": [50, 55] for i in range(5)},
        "all_strong": {f"hold-{i}": [510, 510] for i in range(5)},
        "multi_signal": {f"hold-{i}": [85, 95] for i in range(5)},
    }
    d_costs = dev_profile_costs or default_dev_costs
    h_costs = holdout_profile_costs or default_hold_costs

    d_qual = dev_quality or {
        "rule": True,
        "all_cheap": False,
        "all_strong": True,
        "multi_signal": True,
    }
    h_qual = holdout_quality or {
        "rule": True,
        "all_cheap": False,
        "all_strong": True,
        "multi_signal": True,
    }
    d_lat = dev_latencies or {"rule": 220, "all_cheap": 150, "all_strong": 600, "multi_signal": 250}
    h_lat = holdout_latencies or {
        "rule": 230,
        "all_cheap": 160,
        "all_strong": 620,
        "multi_signal": 260,
    }

    dev_runs: dict[str, list[RunRecord]] = {}
    hold_runs: dict[str, list[RunRecord]] = {}
    annotations: list[BlindAnnotation] = []

    for profile, per_conv in d_costs.items():
        runs = []
        for rep in range(3):
            rid = f"run-dev-{profile}-{rep}"
            lats = {cid: [d_lat.get(profile, 200), d_lat.get(profile, 200)] for cid in per_conv}
            runs.append(
                _make_run(
                    run_id=rid,
                    profile=profile,
                    conv_costs=per_conv,
                    conv_latencies=lats,
                    runtime=runtime,
                    manifest=manifest,
                    strong_calls_per_conv=2 if profile == "all_strong" else 0,
                )
            )
            for cid in per_conv:
                annotations.append(
                    BlindAnnotation(
                        split="dev",
                        profile=profile,
                        run_id=rid,
                        conversation_id=cid,
                        blind=True,
                        label_source="human_blind_review",
                        annotator_id="ann-1",
                        answer_correct=d_qual.get(profile, True),
                        citation_supported=d_qual.get(profile, True),
                    )
                )
        dev_runs[profile] = runs

    for profile, per_conv in h_costs.items():
        runs = []
        for rep in range(3):
            rid = f"run-hold-{profile}-{rep}"
            lats = {cid: [h_lat.get(profile, 200), h_lat.get(profile, 200)] for cid in per_conv}
            runs.append(
                _make_run(
                    run_id=rid,
                    profile=profile,
                    conv_costs=per_conv,
                    conv_latencies=lats,
                    runtime=runtime,
                    manifest=manifest,
                    strong_calls_per_conv=2 if profile == "all_strong" else 0,
                )
            )
            for cid in per_conv:
                annotations.append(
                    BlindAnnotation(
                        split="holdout",
                        profile=profile,
                        run_id=rid,
                        conversation_id=cid,
                        blind=True,
                        label_source="human_blind_review",
                        annotator_id="ann-2",
                        answer_correct=h_qual.get(profile, True),
                        citation_supported=h_qual.get(profile, True),
                    )
                )
        hold_runs[profile] = runs

    bundle = EvidenceBundle(
        provider_mode="real",
        runtime=runtime,
        dataset_manifest=manifest,
        splits={
            "dev": SplitEvidence(conversations=dev_convs, runs=dev_runs),
            "holdout": SplitEvidence(conversations=holdout_convs, runs=hold_runs),
        },
    )
    return bundle.model_dump(mode="json"), annotations


def test_repo_fake_matrix_json_returns_retain_static(tmp_path: Path, capsys):
    matrix_path = tmp_path / "matrix.json"
    matrix_path.write_text(
        json.dumps({"provider": "fake", "quality": "unavailable", "split": "holdout", "runs": {}}),
        encoding="utf-8",
    )
    out_md = tmp_path / "matrix-opt.md"
    exit_code = main(["--evidence", str(matrix_path), "--output", str(out_md), "--json"])
    assert exit_code == 0

    stdout_data = json.loads(capsys.readouterr().out)
    assert stdout_data["decision"] == "retain_static"
    assert stdout_data["recommended_profile"] == "rule"
    assert stdout_data["manual_env_recommendation"] == {"ROUTING_PROFILE": "rule"}
    assert stdout_data["auto_apply"] is False
    assert set(stdout_data["reasons"]) >= {
        "fake_provider_rejected",
        "quality_unavailable",
        "missing_independent_blind_review",
        "missing_dev_split",
        "missing_latency_evidence",
    }
    assert out_md.exists()
    assert out_md.with_suffix(".json").exists()


def test_happy_path_selects_on_dev_verifies_holdout_and_cli_writes_reports(tmp_path: Path):
    payload, annotations = _synthetic_dataset()
    ev_path = tmp_path / "evidence.json"
    blind_path = tmp_path / "blind.jsonl"
    out_md = tmp_path / "report.md"

    ev_path.write_text(json.dumps(payload), encoding="utf-8")
    blind_path.write_text(
        "\n".join(json.dumps(a.model_dump(mode="json")) for a in annotations) + "\n",
        encoding="utf-8",
    )

    exit_code = main(
        ["--evidence", str(ev_path), "--blind-review", str(blind_path), "--output", str(out_md)]
    )
    assert exit_code == 0
    report = json.loads(out_md.with_suffix(".json").read_text(encoding="utf-8"))

    assert report["decision"] == "recommend_profile"
    assert report["recommended_profile"] == "multi_signal"
    assert report["manual_env_recommendation"] == {"ROUTING_PROFILE": "multi_signal"}
    assert report["auto_apply"] is False
    assert report["dev_selected_profile"] == "multi_signal"
    assert report["holdout_evaluated_profiles"] == ["rule", "multi_signal"]
    assert report["exploratory"] is True
    assert report["dev_metrics"]["multi_signal"]["mean_cost_micros"] == 850.0
    assert report["dev_metrics"]["multi_signal"]["paired_cost_reduction_micros_mean"] == 80.0
    assert report["dev_metrics"]["multi_signal"]["answer_accuracy"]["denominator"] == 15
    assert report["holdout_metrics"]["multi_signal"]["latency_p95_ms"] == 260
    assert "export ROUTING_PROFILE=multi_signal" in out_md.read_text(encoding="utf-8")


def test_holdout_failure_retains_static_without_reselecting_other_profile():
    # On dev, multi_signal is cheapest feasible (all_cheap fails dev quality).
    # On holdout, multi_signal fails quality while all_strong passes;
    # optimizer MUST NOT switch to all_strong.
    payload, annotations = _synthetic_dataset(
        holdout_quality={
            "rule": True,
            "all_cheap": False,
            "all_strong": True,
            "multi_signal": False,
        }
    )
    report = optimize_from_payload(payload, blind_annotations=annotations)
    assert report.decision == "retain_static"
    assert report.recommended_profile == "rule"
    assert report.dev_selected_profile == "multi_signal"
    assert report.holdout_evaluated_profiles == ["rule", "multi_signal"]
    assert any(r.startswith("holdout_constraint_failed:") for r in report.reasons)


def test_holdout_cost_regression_over_feasible_rule_retains_static():
    payload, annotations = _synthetic_dataset(
        holdout_profile_costs={
            "rule": {f"hold-{i}": [80, 80] for i in range(5)},
            "multi_signal": {f"hold-{i}": [120, 120] for i in range(5)},
        }
    )
    report = optimize_from_payload(payload, blind_annotations=annotations)
    assert report.decision == "retain_static"
    assert report.recommended_profile == "rule"
    assert report.reasons == ["holdout_cost_savings_not_reproduced"]


def test_tie_cost_on_dev_conservatively_prefers_rule():
    payload, annotations = _synthetic_dataset(
        dev_profile_costs={
            "rule": {f"dev-{i}": [80, 90] for i in range(5)},
            "all_cheap": {f"dev-{i}": [50, 50] for i in range(5)},
            "all_strong": {f"dev-{i}": [500, 500] for i in range(5)},
            "multi_signal": {f"dev-{i}": [80, 90] for i in range(5)},
        }
    )
    report = optimize_from_payload(payload, blind_annotations=annotations)
    assert report.decision == "retain_static"
    assert report.recommended_profile == "rule"
    assert report.reasons == ["baseline_rule_optimal_on_dev"]


def test_latency_sla_disqualifies_slow_candidate():
    payload, annotations = _synthetic_dataset(
        dev_latencies={"rule": 220, "all_cheap": 150, "all_strong": 4500, "multi_signal": 3500}
    )
    report = optimize_from_payload(
        payload,
        blind_annotations=annotations,
        constraints=OptimizationConstraints(max_p95_ms=3000),
    )
    assert report.decision == "retain_static"
    assert report.recommended_profile == "rule"
    assert not report.dev_metrics["multi_signal"].passes_constraints
    failures = report.dev_metrics["multi_signal"].constraint_failures
    assert any("latency_p95_ms>3000" in f for f in failures)


def test_rejects_unknown_usage_and_incomplete_and_reserved():
    payload_unk, ann = _synthetic_dataset()
    payload_unk["splits"]["dev"]["runs"]["multi_signal"][0]["unknown_count"] = 1
    rep_unk = optimize_from_payload(payload_unk, blind_annotations=ann)
    assert rep_unk.decision == "retain_static"
    assert any(r.startswith("unknown_usage_rejected:") for r in rep_unk.reasons)

    payload_res, ann = _synthetic_dataset()
    payload_res["splits"]["dev"]["runs"]["rule"][0]["reserved_micros"] = 10
    rep_res = optimize_from_payload(payload_res, blind_annotations=ann)
    assert rep_res.decision == "retain_static"
    assert any(r.startswith("unresolved_reserved_micros:") for r in rep_res.reasons)

    payload_inc, ann = _synthetic_dataset()
    payload_inc["splits"]["dev"]["runs"]["all_cheap"][0]["complete"] = False
    rep_inc = optimize_from_payload(payload_inc, blind_annotations=ann)
    assert rep_inc.decision == "retain_static"
    assert any(r.startswith("incomplete_or_errored_run:") for r in rep_inc.reasons)

    payload_turn_unk, ann = _synthetic_dataset()
    convs_map = payload_turn_unk["splits"]["dev"]["runs"]["multi_signal"][0]["conversations"]
    first_conv = next(iter(convs_map.values()))
    first_conv["turns"][0]["trace_status"] = "ok_unknown_usage"
    rep_turn_unk = optimize_from_payload(payload_turn_unk, blind_annotations=ann)
    assert rep_turn_unk.decision == "retain_static"
    assert any(r.startswith("unknown_usage_or_incomplete_turn:") for r in rep_turn_unk.reasons)


def test_rejects_duplicate_run_id_and_insufficient_repeats():
    payload_dup, ann = _synthetic_dataset()
    dev_ms_runs = payload_dup["splits"]["dev"]["runs"]["multi_signal"]
    dev_ms_runs[1]["run_id"] = dev_ms_runs[0]["run_id"]
    rep_dup = optimize_from_payload(payload_dup, blind_annotations=ann)
    assert rep_dup.decision == "retain_static"
    assert any(r.startswith("duplicate_run_id:") for r in rep_dup.reasons)

    payload_few, ann = _synthetic_dataset()
    payload_few["splits"]["dev"]["runs"]["multi_signal"].pop()
    rep_few = optimize_from_payload(payload_few, blind_annotations=ann)
    assert rep_few.decision == "retain_static"
    assert "insufficient_repeats:dev:multi_signal" in rep_few.reasons


def test_rejects_mismatched_model_pool_and_sample_alignment_and_split_leakage():
    payload_fp, ann = _synthetic_dataset()
    payload_fp["splits"]["dev"]["runs"]["multi_signal"][0]["runtime_fingerprint"] = "different-fp"
    rep_fp = optimize_from_payload(payload_fp, blind_annotations=ann)
    assert rep_fp.decision == "retain_static"
    assert any(r.startswith("mismatched_runtime_or_model_pool:") for r in rep_fp.reasons)

    payload_align, ann = _synthetic_dataset()
    del payload_align["splits"]["dev"]["runs"]["all_cheap"][0]["conversations"]["dev-0"]
    rep_align = optimize_from_payload(payload_align, blind_annotations=ann)
    assert rep_align.decision == "retain_static"
    assert any(r.startswith("sample_alignment_mismatch:") for r in rep_align.reasons)

    payload_leak, ann = _synthetic_dataset()
    payload_leak["splits"]["holdout"]["conversations"][0]["template_family"] = "fam:dev:0"
    rep_leak = optimize_from_payload(payload_leak, blind_annotations=ann)
    assert rep_leak.decision == "retain_static"
    assert "split_leakage_template_family_overlap" in rep_leak.reasons


def test_rejects_missing_non_blind_and_policy_homologous_labels():
    payload, ann = _synthetic_dataset()
    for c in payload["splits"]["dev"]["conversations"]:
        c["label_source"] = "manual_seed"
    rep_missing = optimize_from_payload(payload, blind_annotations=None)
    assert rep_missing.decision == "retain_static"
    assert set(rep_missing.reasons) >= {
        "missing_independent_blind_review",
        "policy_homologous_labels_rejected",
    }

    non_blind = deepcopy(ann)
    non_blind[0] = non_blind[0].model_copy(update={"blind": False})
    rep_nb = optimize_from_payload(payload, blind_annotations=non_blind)
    assert rep_nb.decision == "retain_static"
    assert "non_blind_review_rejected" in rep_nb.reasons

    homologous = deepcopy(ann)
    homologous[0] = homologous[0].model_copy(update={"label_source": "manual_seed"})
    rep_hom = optimize_from_payload(payload, blind_annotations=homologous)
    assert rep_hom.decision == "retain_static"
    assert "policy_homologous_or_invalid_label_source:manual_seed" in rep_hom.reasons


def test_rejects_fake_provider_and_sensitive_fields_in_input(tmp_path: Path):
    payload, ann = _synthetic_dataset()
    payload_fake = deepcopy(payload)
    payload_fake["provider_mode"] = "fake"
    rep_fake = optimize_from_payload(payload_fake, blind_annotations=ann)
    assert rep_fake.decision == "retain_static"
    assert "fake_provider_rejected" in rep_fake.reasons

    payload_secret = deepcopy(payload)
    payload_secret["runtime"]["api_key"] = "sk-do-not-leak"
    with pytest.raises(ValueError, match="forbidden sensitive field"):
        optimize_from_payload(payload_secret, blind_annotations=ann)

    bad_blind = tmp_path / "bad_blind.json"
    bad_blind.write_text(
        json.dumps(
            {
                "schema_version": "p5_blind_review_v1",
                "annotations": [
                    {
                        **ann[0].model_dump(mode="json"),
                        "text": "user raw message must not be here",
                    }
                ],
            }
        ),
        encoding="utf-8",
    )
    with pytest.raises(ValueError, match="forbidden sensitive field"):
        load_blind_reviews(bad_blind)


def test_escalation_and_draft_constraints_checked():
    payload, ann = _synthetic_dataset()
    enriched = []
    for a in ann:
        if a.profile == "multi_signal" and a.split == "dev":
            enriched.append(
                a.model_copy(
                    update={
                        "draft_acceptance": "reject",
                        "expected_action": Action.HANDOFF,
                        "observed_action": Action.AI_RESOLVED,
                    }
                )
            )
        else:
            enriched.append(a)
    report = optimize_from_payload(payload, blind_annotations=enriched)
    assert report.decision == "retain_static"
    m = report.dev_metrics["multi_signal"]
    assert not m.passes_constraints
    assert any("draft_acceptance<" in f for f in m.constraint_failures)
    assert any("handoff_missed>" in f for f in m.constraint_failures)


def test_build_run_record_drops_raw_text_and_uses_integer_micros():
    runtime = _real_runtime()
    results = [
        ConversationResult(
            conversation_id="conv-1",
            expected_label=Action.AI_RESOLVED,
            predicted_label=Action.AI_RESOLVED,
            source="help",
            scenario="faq",
            split="dev",
            label_source="human_annotation",
            turns=[
                TurnResult(
                    turn_id=0,
                    text="SECRET_USER_PROMPT_13800138000",
                    expected_action=Action.AI_RESOLVED,
                    predicted_action=Action.AI_RESOLVED,
                    task="faq_answer",
                    response="SECRET_ASSISTANT_REPLY",
                    request_id="req-1",
                    cost=0.000123,
                    latency_ms=180,
                    answer_hit=None,
                    trace_status="ok",
                    ticket_fields={"contact": "13800138000"},
                    tier="cheap",
                    route_reason="v1/multi_signal",
                )
            ],
        )
    ]
    rec = build_run_record(
        results,
        profile="multi_signal",
        run_id="run-1",
        runtime=runtime,
        totals={
            "actual": to_micros(0.000123),
            "overage": 0,
            "reserved": 0,
            "unknown": 0,
            "attempts": 1,
        },
        planned_turns=1,
    )
    dumped = json.dumps(rec.model_dump(mode="json"))
    assert "SECRET_USER_PROMPT" not in dumped
    assert "SECRET_ASSISTANT_REPLY" not in dumped
    assert "13800138000" not in dumped
    assert rec.actual_micros == 123
    assert rec.complete is True
    assert rec.conversations["conv-1"].turns[0].latency_ms == 180


@pytest.mark.asyncio
async def test_collect_and_export_evidence_with_mocked_runner_never_calls_paid_api(tmp_path: Path):
    fake_runtime = deepcopy(_real_runtime())
    fake_runtime["models"]["cheap"]["provider"] = "FakeProvider"
    fake_runtime["models"]["strong"]["provider"] = "FakeProvider"

    dev_conv = Conversation(
        conversation_id="c-dev",
        turns=[Turn(turn_id=0, role="user", text="raw dev prompt")],
        final_label=Action.AI_RESOLVED,
        source="help",
        license="MIT",
        language="zh",
        scenario="faq",
        difficulty="simple",
        template_family="fam-dev",
        source_type="real_public",
        label_source="human_annotation",
        split="dev",
    )
    hold_conv = dev_conv.model_copy(
        update={
            "conversation_id": "c-hold",
            "template_family": "fam-hold",
            "split": "holdout",
            "turns": [Turn(turn_id=0, role="user", text="raw holdout prompt")],
        }
    )

    with pytest.raises(ValueError, match="real provider required"):
        await collect_split_evidence(
            conversations=[dev_conv],
            profiles=["rule"],
            repeats=3,
            runtime=fake_runtime,
            require_real=True,
        )

    counter = 0

    class StubRunner:
        def __init__(self, profile: str) -> None:
            nonlocal counter
            counter += 1
            self.run_id = f"stub-run-{profile}-{counter}"
            self.profile = profile

        async def run(self, conversations: list[Conversation]) -> list[ConversationResult]:
            cost_val = 0.000100 if self.profile == "all_cheap" else 0.000200
            return [
                ConversationResult(
                    conversation_id=c.conversation_id,
                    expected_label=c.final_label,
                    predicted_label=c.final_label,
                    source=c.source,
                    scenario=c.scenario,
                    split=c.split,
                    label_source=c.label_source,
                    turns=[
                        TurnResult(
                            turn_id=0,
                            text=c.user_turns[0].text,
                            expected_action=Action.AI_RESOLVED,
                            predicted_action=Action.AI_RESOLVED,
                            task="faq_answer",
                            response="raw assistant response",
                            request_id=f"req-{self.run_id}",
                            cost=cost_val,
                            latency_ms=150,
                            answer_hit=None,
                            trace_status="ok",
                            tier="cheap",
                            route_reason=self.profile,
                        )
                    ],
                )
                for c in conversations
            ]

    async def stub_totals(runtime: dict, scopes: list[str]) -> dict[str, Any]:
        return {
            "actual": current_cost["val"],
            "overage": 0,
            "reserved": 0,
            "unknown": 0,
            "attempts": 1,
        }

    current_cost = {"val": 100}

    def runner_factory(profile: str) -> Any:
        current_cost["val"] = 100 if profile == "all_cheap" else 200
        return StubRunner(profile)

    out_file = tmp_path / "exported.json"
    bundle = await export_evidence(
        dev_conversations=[dev_conv],
        holdout_conversations=[hold_conv],
        dev_profiles=("rule", "all_cheap", "all_strong"),
        holdout_profiles=("rule", "all_cheap"),
        output_path=out_file,
        repeats=3,
        runtime=_real_runtime(),
        runner_factory=runner_factory,
        totals_fn=stub_totals,
        require_real=True,
    )
    saved_text = out_file.read_text(encoding="utf-8")
    assert "raw dev prompt" not in saved_text
    assert "raw assistant response" not in saved_text
    assert "https://api.example.invalid/v1" not in saved_text

    blind_anns: list[BlindAnnotation] = []
    for split_name, split_ev in bundle.splits.items():
        for prof, runs in split_ev.runs.items():
            for r in runs:
                for cid in r.conversations:
                    blind_anns.append(
                        BlindAnnotation(
                            split=split_name,  # type: ignore[arg-type]
                            profile=prof,
                            run_id=r.run_id,
                            conversation_id=cid,
                            blind=True,
                            label_source="human_blind_review",
                            annotator_id="ann-x",
                            answer_correct=True,
                        )
                    )
    blind_file = tmp_path / "exported_blind.json"
    blind_payload = {
        "schema_version": "p5_blind_review_v1",
        "annotations": [a.model_dump(mode="json") for a in blind_anns],
    }
    blind_file.write_text(json.dumps(blind_payload), encoding="utf-8")
    report = optimize_files(evidence_path=out_file, blind_review_path=blind_file)
    assert report.decision == "recommend_profile"
    assert report.recommended_profile == "all_cheap"


def test_save_evidence_blocks_sensitive_keys(tmp_path: Path):
    payload, _ = _synthetic_dataset()
    bundle = EvidenceBundle.model_validate(payload)
    bundle.dataset_manifest["token"] = "secret"
    with pytest.raises(ValueError, match="forbidden sensitive field"):
        save_evidence(bundle, tmp_path / "bad.json")


@pytest.mark.parametrize(
    "case",
    [
        "missing_fingerprint",
        "unverified_overage",
        "missing_attempts",
        "duplicate_request",
        "misaligned_turns",
        "missing_blind_verdict",
        "missing_reserved",
        "changed_revision",
    ],
)
def test_insufficient_evidence_cannot_recommend_a_profile(case):
    # docs/02 §§4/6/8: same inputs, complete independent review, reconciled fees.
    payload, annotations = _synthetic_dataset()
    run = payload["splits"]["dev"]["runs"]["multi_signal"][0]
    turns = run["conversations"]["dev-0"]["turns"]
    if case == "missing_fingerprint":
        del run["runtime_fingerprint"]
    elif case == "unverified_overage":
        run["overage_micros"] = 999999
    elif case == "missing_attempts":
        run["attempts"] = 0
    elif case == "duplicate_request":
        turns[1]["request_id"] = turns[0]["request_id"]
    elif case == "misaligned_turns":
        turns[1]["turn_id"] += 5
    elif case == "missing_blind_verdict":
        annotations[0].answer_correct = None
    elif case == "missing_reserved":
        del run["reserved_micros"]
    elif case == "changed_revision":
        payload["runtime"]["revision"] = "changed"
    report = optimize_from_payload(payload, blind_annotations=annotations)
    assert report.decision == "retain_static" and report.reasons


def test_synthetic_only_evaluation_cannot_recommend_paid_routing():
    payload, reviews = _synthetic_dataset()
    for row in payload["splits"]["holdout"]["conversations"]:
        row["source_type"] = "synthetic_gap"
    result = optimize_from_payload(payload, blind_annotations=reviews)
    assert result.decision == "retain_static"
    assert "synthetic_only:holdout" in result.reasons
