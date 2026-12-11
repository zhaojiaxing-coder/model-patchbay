package com.modelpatchbay.business.gateway;

import lombok.Getter;

@Getter
public class GatewayException extends RuntimeException {

    private final int statusCode;
    private final String code;

    public GatewayException(int statusCode, String code, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.code = code;
    }
}
