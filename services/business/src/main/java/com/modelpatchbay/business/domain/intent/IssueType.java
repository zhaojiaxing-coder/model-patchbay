package com.modelpatchbay.business.domain.intent;

public enum IssueType {
    REFUND("refund"),
    INVOICE("invoice"),
    BUG("bug"),
    UNRESOLVED("unresolved"),
    OUT_OF_SCOPE("out_of_scope"),
    FAQ("faq"),
    HANDOFF("handoff");

    private final String value;

    IssueType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
