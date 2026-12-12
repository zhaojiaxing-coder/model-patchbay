package com.modelpatchbay.business.common;

public enum ActorType {
    SYSTEM(Actor.SYSTEM.value()),
    USER(Actor.USER.value());

    private final String value;

    ActorType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
