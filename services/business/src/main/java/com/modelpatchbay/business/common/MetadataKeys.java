package com.modelpatchbay.business.common;

public final class MetadataKeys {

    public static final String TASK = "task";
    public static final String SCOPE = "scope";
    public static final String SESSION_ID = "session_id";
    public static final String TURN_ID = "turn_id";
    public static final String IDEMPOTENCY_KEY = "idempotency_key";
    public static final String MAX_OUTPUT_TOKENS = "max_output_tokens";
    public static final String BUSINESS_SCOPE = GatewayScopes.BUSINESS;

    private MetadataKeys() {
    }
}
