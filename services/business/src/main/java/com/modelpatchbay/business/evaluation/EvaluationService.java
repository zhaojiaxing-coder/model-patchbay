package com.modelpatchbay.business.evaluation;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.modelpatchbay.business.evaluation.contract.CreateEvaluationRequest;
import com.modelpatchbay.business.evaluation.contract.EvaluationView;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.LinkedHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import io.opentelemetry.api.trace.Span;

@Service
public class EvaluationService {
    private final EvaluationCatalog catalog;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public EvaluationService(JdbcTemplate jdbc, ObjectMapper mapper, EvaluationCatalog catalog) {
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional
    public EvaluationView submit(CreateEvaluationRequest request) {
        var config = catalog.freeze(request.type(), request.config());
        String fingerprint = fingerprint(request.type(), config);
        String jobId = UUID.randomUUID().toString();
        String runId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        String configJson = writeJson(config);
        var event = new LinkedHashMap<String, Object>();
        event.put("event_id", eventId);
        event.put("job_id", jobId);
        event.put("generation", 0);
        event.put("contract_version", 1);
        var spanContext = Span.current().getSpanContext();
        if (spanContext.isValid()) {
            event.put("traceparent", String.format(java.util.Locale.ROOT, "00-%s-%s-%02x",
                    spanContext.getTraceId(), spanContext.getSpanId(), spanContext.getTraceFlags().asByte()));
        }
        String payload = writeJson(event);

        int inserted = jdbc.update("""
                INSERT INTO evaluation_jobs(job_id, run_id, submission_key, job_type, request_fingerprint,
                    frozen_config, status)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, 'QUEUED')
                ON CONFLICT (submission_key) DO NOTHING
                """, jobId, runId, request.idempotencyKey(), request.type(), fingerprint, configJson);
        if (inserted == 0) {
            EvaluationRow existing = findBySubmissionKey(request.idempotencyKey());
            if (!existing.fingerprint().equals(fingerprint)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "idempotency key reused with different input");
            }
            return view(existing);
        }

        jdbc.update("""
                INSERT INTO outbox_events(event_id, job_id, generation, event_type, routing_key, payload)
                VALUES (?, ?, 0, 'evaluation.requested', ?, ?::jsonb)
                """, eventId, jobId, "evaluation." + request.type(), payload);
        return findById(jobId);
    }

    public java.util.List<EvaluationView> recent() {
        return jdbc.query("SELECT * FROM evaluation_jobs ORDER BY created_at DESC LIMIT 50",
                (rs,i) -> view(row(rs)));
    }

    public EvaluationView get(String jobId) {
        return findById(jobId);
    }

    public Map<String, Object> report(String jobId) {
        findById(jobId);
        return jdbc.query("SELECT report FROM evaluation_reports WHERE job_id = ?", rs -> {
            if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "report not available");
            return readMap(rs.getString(1));
        }, jobId);
    }

    @Transactional
    public EvaluationView cancel(String jobId) {

        jdbc.update("""
                UPDATE evaluation_jobs
                SET status = CASE WHEN status = 'QUEUED' OR status = 'RETRY_WAIT'
                                  THEN 'CANCELLED' ELSE 'CANCEL_REQUESTED' END,
                    next_attempt_at=NULL, updated_at = now()
                WHERE job_id = ? AND status IN ('QUEUED','RETRY_WAIT','RUNNING')
                """, jobId);
        return findById(jobId);
    }

    private EvaluationRow findBySubmissionKey(String key) {
        return jdbc.query("SELECT * FROM evaluation_jobs WHERE submission_key = ?", rs -> {
            if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            return row(rs);
        }, key);
    }

    private EvaluationView findById(String id) {
        return jdbc.query("SELECT * FROM evaluation_jobs WHERE job_id = ?", rs -> {
            if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "evaluation not found");
            return view(row(rs));
        }, id);
    }

    private EvaluationRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new EvaluationRow(rs.getString("job_id"), rs.getString("run_id"), rs.getString("job_type"),
                rs.getString("request_fingerprint"), rs.getString("status"), readMap(rs.getString("progress")),
                rs.getInt("retry_count"), rs.getObject("next_attempt_at", OffsetDateTime.class),
                rs.getString("last_error_code"), rs.getString("last_error_message"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
                rs.getInt("claim_no"), rs.getString("request_id"),readMap(rs.getString("frozen_config")));
    }

    private EvaluationView view(EvaluationRow row) {
        var comparable = new TreeMap<>(row.frozen());
        comparable.remove("profile");
        var inputs = new TreeMap<>(row.frozen());
        inputs.keySet().removeAll(java.util.Set.of("runtime","manifest"));
        return new EvaluationView(row.jobId(), row.runId(), row.type(), row.status(), row.progress(), row.retryCount(),
                row.nextAttemptAt(), row.errorCode(), row.errorMessage(), "/api/evaluations/" + row.jobId() + "/report",
                row.createdAt(), row.updatedAt(), row.claimNo(), row.requestId(),
                inputs, fingerprint(row.type(),comparable), "/api/evaluations/" + row.jobId());
    }

    private String fingerprint(String type, Map<String, Object> config) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsBytes(sort(Map.of("type", type, "config", config))));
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
        if (value instanceof java.util.List<?> list) return list.stream().map(this::sort).toList();
        return value;
    }

    private String writeJson(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (Exception e) { throw new IllegalArgumentException("invalid evaluation JSON", e); }
    }

    private Map<String, Object> readMap(String value) {
        try { return mapper.readValue(value, new TypeReference<>() {}); }
        catch (Exception e) { throw new IllegalStateException("invalid stored evaluation JSON", e); }
    }

    private record EvaluationRow(String jobId, String runId, String type, String fingerprint, String status,
                                 Map<String, Object> progress, int retryCount, OffsetDateTime nextAttemptAt,
                                 String errorCode, String errorMessage, OffsetDateTime createdAt,
                                 OffsetDateTime updatedAt, int claimNo, String requestId, Map<String,Object> frozen) {}
}
