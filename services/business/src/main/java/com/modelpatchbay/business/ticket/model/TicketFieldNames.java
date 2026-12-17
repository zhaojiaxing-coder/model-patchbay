package com.modelpatchbay.business.ticket.model;

import com.modelpatchbay.business.intent.IntentDecision.RequiredField;

public final class TicketFieldNames {

    public static final String ORDER_ID = RequiredField.ORDER_ID.value();
    public static final String ISSUE_TYPE = "issue_type";
    public static final String PRIORITY = "priority";
    public static final String CONTACT = RequiredField.CONTACT.value();
    public static final String SUMMARY = RequiredField.SUMMARY.value();

    private TicketFieldNames() {}
}
