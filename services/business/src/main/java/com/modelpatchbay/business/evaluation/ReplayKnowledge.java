package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.model.KnowledgeSnapshotRow;
import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;
import com.modelpatchbay.business.shared.web.ApiResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
class ReplayKnowledge {
    private final EvaluationMapper evalMapper;
    private final boolean enabled;
    private final boolean hybrid;

    ReplayKnowledge(
            EvaluationMapper evalMapper,
            @Value("${KB_ENABLED:false}") boolean enabled,
            @Value("${KB_HYBRID:false}") boolean hybrid) {
        this.evalMapper = evalMapper;
        this.enabled = enabled;
        this.hybrid = hybrid;
    }

    @GetMapping("/api/evaluations/replay-input")
    ApiResponse<Map<String, Object>> current() {
        return ApiResponse.ok(snapshot());
    }

    // One statement sees a consistent pointer and publication even across a rollback.
    Map<String, Object> snapshot() {
        if (!enabled) return Map.of("mode", "bundled", "version", "", "publication", 0L);
        KnowledgeSnapshotRow row = evalMapper.findKnowledgeSnapshot();
        String version = row == null ? null : row.getVersion();
        String mode = version == null ? "bundled" : hybrid ? "hybrid" : "lucene";
        long publication = row == null ? 0L : row.getPublication();
        return Map.of(
                "mode", mode,
                "version", version == null ? "" : version,
                "publication", publication);
    }
}
