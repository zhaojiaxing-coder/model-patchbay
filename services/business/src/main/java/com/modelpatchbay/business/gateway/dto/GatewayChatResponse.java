package com.modelpatchbay.business.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.Data;

import java.util.List;

@Data
public class GatewayChatResponse {

    private String id;
    private String object;
    private Long created;
    private String model;
    private List<GatewayChoice> choices;
    private GatewayUsage usage;
    private GatewayMetadata metadata;

    public String firstContent() {
        if (choices == null || choices.isEmpty() || choices.get(0).getMessage() == null) {
            return "";
        }
        return choices.get(0).getMessage().getContent();
    }

    @Data
    public static class GatewayChoice {

        private Integer index;
        private GatewayChoiceMessage message;

        @JsonProperty("finish_reason")
        private String finishReason;
    }

    @Data
    public static class GatewayChoiceMessage {

        private String role;
        private String content;
    }

    @Data
    public static class GatewayUsage {

        @JsonProperty("prompt_tokens")
        private Integer promptTokens;

        @JsonProperty("completion_tokens")
        private Integer completionTokens;

        @JsonProperty("total_tokens")
        private Integer totalTokens;
    }

    @Data
    public static class GatewayMetadata {

        @JsonProperty("request_id")
        private String requestId;

        private String provider;

        @JsonProperty("route_reason")
        private String routeReason;

        @JsonProperty("prompt_version")
        private String promptVersion;

        private Double cost;
        private String currency;
        private Double reserved;
        private Double overage;

        @JsonProperty("usage_source")
        private String usageSource;

        @JsonProperty("latency_ms")
        private Integer latencyMs;
    }
}
