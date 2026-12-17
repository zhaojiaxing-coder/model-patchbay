package com.modelpatchbay.business.conversation.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.faq.model.FaqEvidence.FaqSource;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class SessionContract {
    private SessionContract() {}

    @Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    public static class CreateSessionRequest {
        String idempotencyKey;
        String inputHash;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CreateSessionResponse {

        private String sessionId;
        private String status;
    }

    @Data
    public static class SessionView {

        private String sessionId;
        private String status;
        private List<MessageView> messages = new ArrayList<>();
        private int ticketCount;
        private String ticketId;
        private Map<String, Object> ticketFields;
        private String handoffState;
    }

    @Data
    public static class MessageView {

        private List<FaqSource> sources = List.of();
        private Integer turnId;
        private String role;
        private String content;
        private String action;
        private String gatewayRequestId;
        private String businessTraceId;
    }

    /** A response is visible only after its turn transaction commits. */
    @Value
    public static class TurnView {
        String status;
        SendMessageResponse response;
        String failureCode;
    }
}
