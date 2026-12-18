package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.contract.EvaluationContract.CreateEvaluationRequest;
import com.modelpatchbay.business.evaluation.contract.EvaluationContract.EvaluationView;
import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;

import io.opentelemetry.api.trace.Span;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class EvaluationServiceImpl implements EvaluationService {
    private final EvaluationCatalog catalog;
    private final EvaluationJobReader jobs;
    private final EvaluationMapper evalMapper;
    private final ObjectMapper mapper;

    @Transactional
    @Override
    public EvaluationView submit(CreateEvaluationRequest request) {
        var config = catalog.freeze(request.getType(), request.getConfig());
        String fingerprint = jobs.fingerprint(request.getType(), config);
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
            event.put(
                    "traceparent",
                    String.format(
                            java.util.Locale.ROOT,
                            "00-%s-%s-%02x",
                            spanContext.getTraceId(),
                            spanContext.getSpanId(),
                            spanContext.getTraceFlags().asByte()));
        }
        String payload = writeJson(event);

        int inserted =
                evalMapper.insertJobIfAbsent(
                        jobId,
                        runId,
                        request.getIdempotencyKey(),
                        request.getType(),
                        fingerprint,
                        configJson);
        if (inserted == 0) {
            var existing = jobs.findBySubmissionKey(request.getIdempotencyKey());
            if (!existing.getFingerprint().equals(fingerprint)) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "idempotency key reused with different input");
            }
            return jobs.view(existing);
        }

        evalMapper.insertRequestedOutboxEvent(
                eventId, jobId, "evaluation." + request.getType(), payload);
        return jobs.findById(jobId);
    }

    @Override
    public List<EvaluationView> recent() {
        return jobs.recent();
    }

    @Override
    public EvaluationView get(String jobId) {
        return jobs.findById(jobId);
    }

    @Override
    public Map<String, Object> report(String jobId) {
        return jobs.report(jobId);
    }

    @Transactional
    @Override
    public EvaluationView cancel(String jobId) {
        evalMapper.cancelJob(jobId);
        return jobs.findById(jobId);
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid evaluation JSON", e);
        }
    }
}
