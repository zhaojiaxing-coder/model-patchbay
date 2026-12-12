package com.modelpatchbay.business.infrastructure.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

@Data
public class GatewayMetadata {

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
