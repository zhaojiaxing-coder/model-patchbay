package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.contract.EvaluationContract.EvaluationView;

import lombok.RequiredArgsConstructor;
import lombok.Value;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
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
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    List<EvaluationView> recent() {
        return jdbc.query(
                "SELECT * FROM evaluation_jobs ORDER BY created_at DESC LIMIT 50",
                (rs, i) -> view(row(rs)));
    }

    Map<String, Object> report(String jobId) {
        findById(jobId);
        return jdbc.query(
                "SELECT report FROM evaluation_reports WHERE job_id = ?",
                rs -> {
                    if (!rs.next())
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND, "report not available");
                    return readMap(rs.getString(1));
                },
                jobId);
    }

    EvaluationRow findBySubmissionKey(String key) {
        return jdbc.query(
                "SELECT * FROM evaluation_jobs WHERE submission_key = ?",
                rs -> {
                    if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                    return row(rs);
                },
                key);
    }

    EvaluationView findById(String id) {
        return jdbc.query(
                "SELECT * FROM evaluation_jobs WHERE job_id = ?",
                rs -> {
                    if (!rs.next())
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND, "evaluation not found");
                    return view(row(rs));
                },
                id);
    }

    private EvaluationRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new EvaluationRow(
                rs.getString("job_id"),
                rs.getString("run_id"),
                rs.getString("job_type"),
                rs.getString("request_fingerprint"),
                rs.getString("status"),
                readMap(rs.getString("progress")),
                rs.getInt("retry_count"),
                rs.getObject("next_attempt_at", OffsetDateTime.class),
                rs.getString("last_error_code"),
                rs.getString("last_error_message"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getInt("claim_no"),
                rs.getString("request_id"),
                readMap(rs.getString("frozen_config")));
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
