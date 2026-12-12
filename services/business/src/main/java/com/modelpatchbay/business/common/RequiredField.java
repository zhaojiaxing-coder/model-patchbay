package com.modelpatchbay.business.common;

public enum RequiredField {
    ORDER_ID(FieldNames.ORDER_ID),
    SUMMARY(FieldNames.SUMMARY),
    CONTACT(FieldNames.CONTACT);

    private final String value;

    RequiredField(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
