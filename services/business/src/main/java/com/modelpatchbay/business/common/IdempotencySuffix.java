package com.modelpatchbay.business.common;

public final class IdempotencySuffix {

    public static final String TICKET = ":ticket";
    public static final String HANDOFF = ":handoff";
    public static final String CREATED = ":created";

    private IdempotencySuffix() {
    }
}
