package com.modelpatchbay.business.infrastructure.gateway.stream;

import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatRequest;

public interface GatewayStreamClient {

    GatewayStreamHandle open(GatewayChatRequest request);
}
