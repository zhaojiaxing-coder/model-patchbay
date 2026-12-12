package com.modelpatchbay.business.infrastructure.gateway.dto;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;

@Data
public class GatewayChatRequest {

    private String model;
    private List<GatewayMessage> messages = new ArrayList<>();
    private boolean stream;
    private Map<String, Object> metadata = new LinkedHashMap<>();
}
