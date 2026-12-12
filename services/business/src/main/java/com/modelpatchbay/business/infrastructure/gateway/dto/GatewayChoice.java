package com.modelpatchbay.business.infrastructure.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

@Data
public class GatewayChoice {

    private Integer index;
    private GatewayChoiceMessage message;

    @JsonProperty("finish_reason")
    private String finishReason;
}
