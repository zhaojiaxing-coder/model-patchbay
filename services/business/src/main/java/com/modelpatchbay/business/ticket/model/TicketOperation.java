package com.modelpatchbay.business.ticket.model;

public enum TicketOperation {
    TICKET("ticket");

    private final String value;

    TicketOperation(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
