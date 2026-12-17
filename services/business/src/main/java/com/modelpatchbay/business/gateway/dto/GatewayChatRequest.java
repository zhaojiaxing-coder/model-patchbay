package com.modelpatchbay.business.gateway.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Data
public class GatewayChatRequest {

    private String model;
    private List<GatewayMessage> messages = new ArrayList<>();
    private boolean stream;
    private Map<String, Object> metadata = new LinkedHashMap<>();

    @Data
    public static class GatewayMessage {

        private String role;
        private String content;

        public GatewayMessage() {}

        public GatewayMessage(String role, String content) {
            this.role = role;
            this.content = content;
        }
    }
}
