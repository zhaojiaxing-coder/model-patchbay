package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.contract.EvaluationContract.EvaluationView;
import com.modelpatchbay.business.evaluation.model.EvaluationJobRecord;
import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;

import lombok.RequiredArgsConstructor;
import lombok.Value;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Maps the stored job and frozen input to the public view, with separate comparison identity. */
@Component
@RequiredArgsConstructor
final class EvaluationJobReader {
    private final EvaluationMapper evalMapper;
    private final ObjectMapper mapper;

    List<EvaluationView> recent() {
        return evalMapper.listRecentJobs().stream().map(r -> view(row(r))).toList();
    }

    Map<String, Object> report(String jobId) {
        findById(jobId);
        String json = evalMapper.findReportJson(jobId);
        if (json == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "report not available");
        }
        return readMap(json);
    }

    EvaluationRow findBySubmissionKey(String key) {
        EvaluationJobRecord record = evalMapper.findJobBySubmissionKey(key);
        if (record == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return row(record);
    }

    EvaluationView findById(String id) {
        EvaluationJobRecord record = evalMapper.findJobById(id);
        if (record == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "evaluation not found");
        }
        return view(row(record));
    }

    private EvaluationRow row(EvaluationJobRecord record) {
        return new EvaluationRow(
                record.getJobId(),
                record.getRunId(),
                record.getJobType(),
                record.getRequestFingerprint(),
                record.getStatus(),
                readMap(record.getProgress()),
                record.getRetryCount(),
                record.getNextAttemptAt(),
                record.getLastErrorCode(),
                record.getLastErrorMessage(),
                record.getCreatedAt(),
                record.getUpdatedAt(),
                record.getClaimNo(),
                record.getRequestId(),
                readMap(record.getFrozenConfig()));
    }

    EvaluationView view(EvaluationRow row) {
        var comparable = new TreeMap<>(row.getFrozen());
        comparable.remove("profile");
        var inputs = new TreeMap<>(row.getFrozen());
        inputs.keySet().removeAll(java.util.Set.of("runtime", "manifest"));
        return new EvaluationView(
                row.getJobId(),
                row.getRunId(),
                row.getType(),
                row.getStatus(),
                row.getProgress(),
                row.getRetryCount(),
                row.getNextAttemptAt(),
                row.getErrorCode(),
                row.getErrorMessage(),
                "/api/evaluations/" + row.getJobId() + "/report",
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getClaimNo(),
                row.getRequestId(),
                inputs,
                fingerprint(row.getType(), comparable),
                "/api/evaluations/" + row.getJobId());
    }

    String fingerprint(String type, Map<String, Object> config) {
        try {
            byte[] bytes =
                    MessageDigest.getInstance("SHA-256")
                            .digest(
                                    mapper.writeValueAsBytes(
                                            sort(Map.of("type", type, "config", config))));
            return HexFormat.of().formatHex(bytes);
        } catch (Exception e) {
            throw new IllegalStateException("could not fingerprint evaluation", e);
        }
    }

    private Object sort(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new TreeMap<String, Object>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), sort(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(this::sort).toList();
        return value;
    }

    private Map<String, Object> readMap(String value) {
        try {
            return mapper.readValue(value, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("invalid stored evaluation JSON", e);
        }
    }

    @Value
    static class EvaluationRow {
        String jobId;
        String runId;
        String type;
        String fingerprint;
        String status;
        Map<String, Object> progress;
        int retryCount;
        OffsetDateTime nextAttemptAt;
        String errorCode;
        String errorMessage;
        OffsetDateTime createdAt;
        OffsetDateTime updatedAt;
        int claimNo;
        String requestId;
        Map<String, Object> frozen;
    }
}
