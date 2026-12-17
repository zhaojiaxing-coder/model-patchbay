package com.modelpatchbay.business.ticket.application;

import com.modelpatchbay.business.intent.IntentDecision.IssueType;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.ticket.model.TicketFieldNames;
import com.modelpatchbay.business.ticket.model.TicketPriority;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
final class TicketFieldPolicy {
    Map<String, Object> merge(Map<String, Object> existing, Map<String, Object> supplied) {
        validateFields(supplied);
        Map<String, Object> fields = new LinkedHashMap<>(existing);
        fields.putAll(supplied);
        String issue = fields.get(TicketFieldNames.ISSUE_TYPE) instanceof String value ? value : "";
        String summary = fields.get(TicketFieldNames.SUMMARY) instanceof String value ? value : "";
        String order = fields.get(TicketFieldNames.ORDER_ID) instanceof String value ? value : "";
        if (summary.isBlank()
                || issue.isBlank()
                || ((IssueType.REFUND.value().equals(issue)
                                || IssueType.INVOICE.value().equals(issue))
                        && order.isBlank())) {
            throw invalidFields();
        }
        return fields;
    }

    private void validateFields(Map<String, Object> fields) {
        Map<String, Integer> limits =
                Map.of(
                        TicketFieldNames.ORDER_ID,
                        64,
                        TicketFieldNames.ISSUE_TYPE,
                        32,
                        TicketFieldNames.PRIORITY,
                        6,
                        TicketFieldNames.CONTACT,
                        255,
                        TicketFieldNames.SUMMARY,
                        200);
        for (var entry : fields.entrySet()) {
            Integer limit = limits.get(entry.getKey());
            if (limit == null
                    || !(entry.getValue() instanceof String value)
                    || value.length() > limit
                    || value.indexOf('\0') >= 0) {
                throw invalidFields();
            }
            if (!TicketFieldNames.CONTACT.equals(entry.getKey()) && value.isBlank()) {
                throw invalidFields();
            }
        }
        Object priority = fields.get(TicketFieldNames.PRIORITY);
        if (priority != null
                && !List.of(TicketPriority.HIGH.value(), TicketPriority.NORMAL.value())
                        .contains(priority)) {
            throw invalidFields();
        }
        Object issue = fields.get(TicketFieldNames.ISSUE_TYPE);
        if (issue != null
                && java.util.Arrays.stream(IssueType.values())
                        .noneMatch(value -> value.value().equals(issue))) {
            throw invalidFields();
        }
    }

    private BusinessException invalidFields() {
        return new BusinessException(
                HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TICKET_FIELDS, "invalid ticket fields");
    }
}
