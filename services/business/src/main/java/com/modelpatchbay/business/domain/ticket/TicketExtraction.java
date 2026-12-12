package com.modelpatchbay.business.domain.ticket;

import java.util.List;
import lombok.Getter;

@Getter
public class TicketExtraction {

    private final TicketFields fields;
    private final List<String> missingFields;

    public TicketExtraction(TicketFields fields, List<String> missingFields) {
        this.fields = fields;
        this.missingFields = List.copyOf(missingFields);
    }

    public boolean isComplete() {
        return missingFields.isEmpty();
    }
}
