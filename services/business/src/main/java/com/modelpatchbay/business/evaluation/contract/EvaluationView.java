package com.modelpatchbay.business.evaluation.contract;

import java.time.OffsetDateTime;
import java.util.Map;

public record EvaluationView(
        String jobId,
        String runId,
        String type,
        String status,
        Map<String, Object> progress,
        int retryCount,
        OffsetDateTime nextAttemptAt,
        String errorCode,
        String errorMessage,
        String reportUrl,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        int claimNo,
        String requestId,
        Map<String,Object> config,
        String comparisonKey,
        String statusUrl
) {}
