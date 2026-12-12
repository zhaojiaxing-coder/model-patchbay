package com.modelpatchbay.business.gateway;

import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.gateway.dto.GatewayChatResponse;
import java.util.Map;

public interface GatewayClient {
    GatewayChatResponse chat(GatewayChatRequest request);

    Map<String, Object> trace(String requestId);
}
