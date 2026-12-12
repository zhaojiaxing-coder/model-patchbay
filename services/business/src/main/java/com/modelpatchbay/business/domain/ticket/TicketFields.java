package com.modelpatchbay.business.domain.ticket;

import com.modelpatchbay.business.common.FieldNames;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;

@Data
public class TicketFields {

    private String orderId;
    private String issueType;
    private String priority;
    private String contact;
    private String summary;

    public Map<String, Object> toMap() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(FieldNames.ORDER_ID, orderId);
        values.put(FieldNames.ISSUE_TYPE, issueType);
        values.put(FieldNames.PRIORITY, priority);
        values.put(FieldNames.CONTACT, contact);
        values.put(FieldNames.SUMMARY, summary);
        return values;
    }
}
