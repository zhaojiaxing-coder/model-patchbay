package com.modelpatchbay.business.common;

public enum ErrorCode {
    VALIDATION_ERROR("VALIDATION_ERROR"),
    DUPLICATE_REQUEST("DUPLICATE_REQUEST"),
    INTERNAL_ERROR("INTERNAL_ERROR"),
    SESSION_NOT_FOUND("SESSION_NOT_FOUND"),
    IDEMPOTENCY_CONFLICT("IDEMPOTENCY_CONFLICT"),
    TURN_PERSIST_FAILED("TURN_PERSIST_FAILED"),
    GATEWAY_STREAM_ERROR("GATEWAY_STREAM_ERROR");

    private final String value;

    ErrorCode(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
