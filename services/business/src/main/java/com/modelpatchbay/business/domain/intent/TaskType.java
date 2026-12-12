package com.modelpatchbay.business.domain.intent;

public enum TaskType {
    FAQ_ANSWER("faq_answer"),
    TICKET_EXTRACT("ticket_extract"),
    INTENT("intent");

    private final String value;

    TaskType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
