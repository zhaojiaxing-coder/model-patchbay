package com.modelpatchbay.business.gateway.dto;

import lombok.Data;

@Data
public class GatewayMessage {

    private String role;
    private String content;

    public GatewayMessage() {
    }

    public GatewayMessage(String role, String content) {
        this.role = role;
        this.content = content;
    }
}
