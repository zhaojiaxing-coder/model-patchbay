package com.modelpatchbay.business.intent;

import lombok.Getter;

import java.util.List;

@Getter
public class IntentDecision {

    private final IntentAction action;
    private final TaskType task;
    private final IssueType issueType;
    private final List<RequiredField> requiredFields;
    private final DecisionReason reason;

    public IntentDecision(
            IntentAction action,
            TaskType task,
            IssueType issueType,
            List<RequiredField> requiredFields,
            DecisionReason reason) {
        this.action = action;
        this.task = task;
        this.issueType = issueType;
        this.requiredFields = List.copyOf(requiredFields);
        this.reason = reason;
    }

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

    public enum DecisionReason {
        HANDOFF_KEYWORD,
        OUT_OF_SCOPE,
        UNRESOLVED,
        BUG_TICKET,
        FAQ_DEFAULT,
        FAQ_NO_EVIDENCE,
        REFUND_TICKET,
        REFUND_FAQ,
        REFUND_MISSING_ORDER,
        INVOICE_TICKET,
        INVOICE_FAQ,
        INVOICE_MISSING_ORDER;

        public String value() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }
}
