package com.modelpatchbay.business.infrastructure.gateway.dto;

import java.util.List;
import lombok.Data;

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
}
