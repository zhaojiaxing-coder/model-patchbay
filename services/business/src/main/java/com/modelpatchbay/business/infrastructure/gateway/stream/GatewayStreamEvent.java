package com.modelpatchbay.business.infrastructure.gateway.stream;

import lombok.Data;

@Data
public class GatewayStreamEvent {

    private String kind;
    private String content;
    private String finishReason;
    private boolean incomplete;
    private String code;
    private String message;
    private String requestId;
}
