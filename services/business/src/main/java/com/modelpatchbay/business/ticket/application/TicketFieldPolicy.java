package com.modelpatchbay.business.ticket.application;

import com.modelpatchbay.business.intent.IssueType;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.ticket.model.FieldNames;
import com.modelpatchbay.business.ticket.model.TicketPriority;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class TicketFieldPolicy {
    Map<String, Object> merge(Map<String, Object> existing, Map<String, Object> supplied) {
        validateFields(supplied);
        Map<String, Object> fields = new LinkedHashMap<>(existing);
        fields.putAll(supplied);
        String issue = fields.get(FieldNames.ISSUE_TYPE) instanceof String value ? value : "";
        String summary = fields.get(FieldNames.SUMMARY) instanceof String value ? value : "";
        String order = fields.get(FieldNames.ORDER_ID) instanceof String value ? value : "";
        if (summary.isBlank() || issue.isBlank()
                || ((IssueType.REFUND.value().equals(issue) || IssueType.INVOICE.value().equals(issue))
                    && order.isBlank())) {
            throw invalidFields();
        }
        return fields;
    }

    private void validateFields(Map<String, Object> fields) {
        Map<String, Integer> limits = Map.of(
                FieldNames.ORDER_ID, 64, FieldNames.ISSUE_TYPE, 32,
                FieldNames.PRIORITY, 6, FieldNames.CONTACT, 255, FieldNames.SUMMARY, 200);
        for (var entry : fields.entrySet()) {
            Integer limit = limits.get(entry.getKey());
            if (limit == null || !(entry.getValue() instanceof String value)
                    || value.length() > limit || value.indexOf('\0') >= 0) {
                throw invalidFields();
            }
            if (!FieldNames.CONTACT.equals(entry.getKey()) && value.isBlank()) {
                throw invalidFields();
            }
        }
        Object priority = fields.get(FieldNames.PRIORITY);
        if (priority != null && !List.of(TicketPriority.HIGH.value(), TicketPriority.NORMAL.value()).contains(priority)) {
            throw invalidFields();
        }
        Object issue = fields.get(FieldNames.ISSUE_TYPE);
        if (issue != null && java.util.Arrays.stream(IssueType.values()).noneMatch(value -> value.value().equals(issue))) {
            throw invalidFields();
        }
    }

    private BusinessException invalidFields() {
        return new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_TICKET_FIELDS", "invalid ticket fields");
    }
}
