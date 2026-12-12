package com.modelpatchbay.business.domain.intent;

import java.util.List;
import lombok.Getter;

@Getter
public class IntentDecision {

    private final Action action;
    private final String task;
    private final String issueType;
    private final List<String> requiredFields;
    private final String reason;

    public IntentDecision(
            Action action,
            String task,
            String issueType,
            List<String> requiredFields,
            String reason
    ) {
        this.action = action;
        this.task = task;
        this.issueType = issueType;
        this.requiredFields = List.copyOf(requiredFields);
        this.reason = reason;
    }
}
