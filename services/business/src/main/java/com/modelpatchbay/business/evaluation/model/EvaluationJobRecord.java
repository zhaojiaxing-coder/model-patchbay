package com.modelpatchbay.business.evaluation.model;

import lombok.Data;

import java.time.OffsetDateTime;

@Data
public class EvaluationJobRecord {
    private String jobId;
    private String runId;
    private String jobType;
    private String requestFingerprint;
    private String status;
    private String progress;
    private int retryCount;
    private OffsetDateTime nextAttemptAt;
    private String lastErrorCode;
    private String lastErrorMessage;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
    private int claimNo;
    private String requestId;
    private String frozenConfig;
}
