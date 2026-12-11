package com.modelpatchbay.business.gateway.stream;

import com.modelpatchbay.business.gateway.api.GatewayChatRequest;

public interface GatewayStreamClient {

    GatewayStreamHandle open(GatewayChatRequest request);
}
