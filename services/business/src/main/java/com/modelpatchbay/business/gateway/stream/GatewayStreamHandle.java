package com.modelpatchbay.business.gateway.stream;

public interface GatewayStreamHandle extends AutoCloseable {

    GatewayStream stream();

    void cancel();

    @Override
    void close();
}
