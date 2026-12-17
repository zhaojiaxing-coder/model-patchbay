package com.modelpatchbay.business.ticket.contract;

import jakarta.validation.constraints.Size;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public final class TicketContract {
    private TicketContract() {}

    @Data
    public static class TicketDecisionRequest {

        @Size(max = 128)
        private String idempotencyKey;

        private Map<String, Object> fields;
    }

    @Data
    public static class TicketView {

        private String id;
        private String sessionId;
        private Integer sourceTurnId;
        private String status;
        private Map<String, Object> fields;
        private List<String> missingFields;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;
    }
}
