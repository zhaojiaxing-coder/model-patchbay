package com.modelpatchbay.business.intent;

public enum RequiredField {
    ORDER_ID("order_id"),
    SUMMARY("summary"),
    CONTACT("contact");

    private final String value;

    RequiredField(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
