package com.modelpatchbay.business.common;

public enum Actor {
    SYSTEM("system"),
    USER("user");

    private final String value;

    Actor(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
