package com.modelpatchbay.business.shared;

public enum AuditActor {
    SYSTEM("system"),
    USER("user");

    private final String value;

    AuditActor(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
