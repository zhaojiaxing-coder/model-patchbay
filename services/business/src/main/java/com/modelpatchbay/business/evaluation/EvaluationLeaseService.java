package com.modelpatchbay.business.evaluation;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.AllArgsConstructor;
import lombok.ToString;
import lombok.Value;

import tools.jackson.databind.JsonNode;

import java.util.*;

public interface EvaluationLeaseService {
    enum JobStatus {
        QUEUED,
        RUNNING,
        RETRY_WAIT,
        CANCEL_REQUESTED,
        CANCELLED,
        SUCCEEDED,
        FAILED,
        BLOCKED_RECONCILIATION
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    @ToString(exclude = "token")
    class Claim {
        String token;
        int number;
        String runId;
        String type;
        JsonNode config;
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    class Observation {
        String conversation;
        int turn;
        String action;
        String session;
        String request;
        String trace;
        List<String> sources;
        String ticket;
        String handoff;
        Long micros;
        Integer latency;
        Integer replayMs;
        String businessTrace;
        String reason;
        String expected;
        Boolean evidenceHit;
        Integer tickets;
        String traceStatus;
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    class Summary {
        @JsonProperty("quality_gate")
        String qualityGate;

        @JsonProperty("n_conversations")
        int conversationCount;

        @JsonProperty("n_turns")
        int turnCount;

        double accuracy;

        @JsonProperty("turn_accuracy")
        double turnAccuracy;

        Map<String, Map<String, Number>> confusion;

        @JsonProperty("provider_mode")
        String providerMode;

        @JsonProperty("reserved_micros")
        Long reservedMicros;

        @JsonProperty("field_f1")
        Double fieldF1;

        @JsonProperty("evidence_hits")
        Integer evidenceHits;

        @JsonProperty("evidence_support")
        Integer evidenceSupport;

        @JsonProperty("skipped_turns")
        Integer skippedTurns;

        @JsonProperty("ticket_missed")
        int ticketMissed;

        @JsonProperty("ticket_false")
        int ticketFalse;

        @JsonProperty("handoff_missed")
        int handoffMissed;

        @JsonProperty("handoff_false")
        int handoffFalse;
    }

    Claim claim(String id, String event, int generation);

    String renew(String id, String token);

    void progress(String id, String token, Observation row);

    void complete(String id, String token, Summary report);

    void fail(String id, String token, String code, String request, boolean retryable);

    void resume(String id, String request);

    void reap();

    List<Map<String, Object>> suspended();

    void retry(String event);
}
