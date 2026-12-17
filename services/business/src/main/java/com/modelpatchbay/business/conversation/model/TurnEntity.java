package com.modelpatchbay.business.conversation.model;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class TurnEntity {

    private String sessionId;
    private Integer turnId;
    private String idempotencyKey;
    private String requestHash;
    private String claimToken;
    private String status;
    private String failureCode;
    private String businessTraceId;
    private String gatewayRequestId;
    private String responseJson;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public enum TurnStatus {
        PROCESSING,
        COMPLETED,
        FAILED
    }
}
