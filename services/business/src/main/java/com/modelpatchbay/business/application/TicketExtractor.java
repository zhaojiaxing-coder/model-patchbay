package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.ticket.*;

import com.modelpatchbay.business.common.FieldNames;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class TicketExtractor {

    private static final Pattern ORDER_ID = Pattern.compile("\\b[A-Z]{1,4}-?\\d{6,}\\b");
    private static final Pattern CONTACT = Pattern.compile(
            "(\\b1[3-9]\\d{9}\\b)|([\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,})"
    );

    public TicketExtraction extract(
            String text,
            String issueType,
            List<String> requiredFields
    ) {
        TicketFields fields = new TicketFields();
        fields.setOrderId(firstMatch(ORDER_ID, text));
        fields.setIssueType(issueType);
        fields.setPriority(priority(text));
        fields.setContact(firstMatch(CONTACT, text));
        fields.setSummary(text.length() > 200 ? text.substring(0, 200) : text);

        List<String> missing = new ArrayList<>();
        for (String required : requiredFields) {
            if (FieldNames.ORDER_ID.equals(required) && fields.getOrderId() == null) {
                missing.add(required);
            }
            if (FieldNames.SUMMARY.equals(required)
                    && (fields.getSummary() == null || fields.getSummary().isBlank())) {
                missing.add(required);
            }
        }
        return new TicketExtraction(fields, missing);
    }

    private String priority(String text) {
        if (text.contains("投诉") || text.contains("紧急")
                || text.contains("闪退") || text.contains("崩溃")) {
            return TicketPriority.HIGH.value();
        }
        return TicketPriority.NORMAL.value();
    }

    private String firstMatch(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group() : null;
    }
}
