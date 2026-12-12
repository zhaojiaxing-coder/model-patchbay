package com.modelpatchbay.business.common;

public enum GatewayTask {
    FAQ_ANSWER("faq_answer"),
    TICKET_EXTRACT("ticket_extract"),
    INTENT("intent");

    private final String value;

    GatewayTask(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
