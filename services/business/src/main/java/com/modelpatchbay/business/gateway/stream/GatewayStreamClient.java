package com.modelpatchbay.business.gateway.stream;

import com.modelpatchbay.business.gateway.dto.GatewayChatRequest;

public interface GatewayStreamClient {

    GatewayStreamHandle open(GatewayChatRequest request);
}
