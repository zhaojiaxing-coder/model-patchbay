package com.modelpatchbay.business.evaluation.model;

import lombok.Data;

@Data
public class ClaimedJobRow {
    private String claimToken;
    private int claimNo;
    private String runId;
    private String jobType;
    private String frozenConfig;
}
