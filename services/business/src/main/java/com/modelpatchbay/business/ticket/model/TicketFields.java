package com.modelpatchbay.business.ticket.model;

import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

@Data
public class TicketFields {

    private String orderId;
    private String issueType;
    private String priority;
    private String contact;
    private String summary;

    public Map<String, Object> toMap() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(TicketFieldNames.ORDER_ID, orderId);
        values.put(TicketFieldNames.ISSUE_TYPE, issueType);
        values.put(TicketFieldNames.PRIORITY, priority);
        values.put(TicketFieldNames.CONTACT, contact);
        values.put(TicketFieldNames.SUMMARY, summary);
        return values;
    }
}
