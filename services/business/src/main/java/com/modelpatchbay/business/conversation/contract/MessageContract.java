package com.modelpatchbay.business.conversation.contract;

import com.modelpatchbay.business.faq.model.FaqEvidence.FaqSource;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import lombok.Data;

import java.util.List;
import java.util.Map;

public final class MessageContract {
    private MessageContract() {}

    @Data
    public static class SendMessageRequest {

        @NotNull private Integer turnId;

        @NotBlank
        @Size(max = 4000)
        private String content;

        @Size(max = 128)
        private String idempotencyKey;
    }

    @Data
    public static class SendMessageResponse {

        private List<FaqSource> sources = List.of();
        private String sessionId;
        private Integer turnId;
        private String action;
        private String decisionReason;
        private String reply;
        private String sessionStatus;
        private int ticketCount;
        private String ticketId;
        private Map<String, Object> ticketFields;
        private String handoffState;
        private String businessTraceId;
        private String gatewayRequestId;
    }

    @Data
    public static class HandoffRequest {

        @NotNull private Integer turnId;

        @Size(max = 128)
        private String idempotencyKey;

        @Size(max = 255)
        private String reason;
    }

    @Data
    public static class HandoffResponse {

        private String sessionId;
        private String handoffState;
        private int ticketCount;
    }
}
