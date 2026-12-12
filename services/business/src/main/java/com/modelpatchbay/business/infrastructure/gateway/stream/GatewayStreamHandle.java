package com.modelpatchbay.business.infrastructure.gateway.stream;

public interface GatewayStreamHandle extends AutoCloseable {

    GatewayStream stream();

    void cancel();

    @Override
    void close();
}
