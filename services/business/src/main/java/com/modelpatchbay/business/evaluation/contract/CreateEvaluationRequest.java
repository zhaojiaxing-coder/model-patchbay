package com.modelpatchbay.business.evaluation.contract;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Map;

public record CreateEvaluationRequest(
        @NotBlank @Pattern(regexp = "gateway_compare|business_replay") String type,
        @NotNull Map<String, Object> config,
        @NotBlank @Size(max = 128) String idempotencyKey
) {}
