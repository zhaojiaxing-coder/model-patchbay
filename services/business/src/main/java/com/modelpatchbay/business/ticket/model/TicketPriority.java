package com.modelpatchbay.business.ticket.model;

public enum TicketPriority {
    HIGH("high"),
    NORMAL("normal");

    private final String value;

    TicketPriority(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
