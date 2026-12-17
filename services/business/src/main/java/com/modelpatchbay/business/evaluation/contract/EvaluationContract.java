package com.modelpatchbay.business.evaluation.contract;

import com.fasterxml.jackson.annotation.JsonCreator;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;
import lombok.Value;

import java.time.OffsetDateTime;
import java.util.Map;

public final class EvaluationContract {
    private EvaluationContract() {}

    @Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    public static class CreateEvaluationRequest {
        @NotBlank
        @Pattern(regexp = "gateway_compare|business_replay")
        String type;

        @NotNull Map<String, Object> config;

        @NotBlank
        @Size(max = 128)
        String idempotencyKey;
    }

    @Value
    public static class EvaluationView {
        String jobId;
        String runId;
        String type;
        String status;
        Map<String, Object> progress;
        int retryCount;
        OffsetDateTime nextAttemptAt;
        String errorCode;
        String errorMessage;
        String reportUrl;
        OffsetDateTime createdAt;
        OffsetDateTime updatedAt;
        int claimNo;
        String requestId;
        Map<String, Object> config;
        String comparisonKey;
        String statusUrl;
    }
}
