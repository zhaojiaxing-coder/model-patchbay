package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.EvaluationLeaseService.Observation;
import com.modelpatchbay.business.evaluation.EvaluationLeaseService.Summary;
import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** Called after lease validation, inside the owning job transaction. */
@Component
@RequiredArgsConstructor
final class EvaluationResultWriter {
    private final EvaluationMapper evalMapper;
    private final ObjectMapper json;

    private enum QualityGate {
        PASS,
        FAIL,
        UNAVAILABLE
    }

    private static final Set<String> QUALITY_GATES =
            Arrays.stream(QualityGate.values())
                    .map(gate -> gate.name().toLowerCase(Locale.ROOT))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());

    void recordProgress(String id, Observation row) {
        evalMapper.upsertEvaluationResult(
                id, row.getConversation(), row.getTurn(), json.writeValueAsString(row));
        evalMapper.updateJobProgress(id);
    }

    boolean saveReport(String id, Summary report) {
        if (report == null
                || report.getTurnCount() < 1
                || report.getConfusion() == null
                || !QUALITY_GATES.contains(report.getQualityGate())) return false;
        int inserted =
                evalMapper.insertEvaluationReport(
                        id, json.writeValueAsString(report), report.getTurnCount());
        return inserted == 1;
    }
}
