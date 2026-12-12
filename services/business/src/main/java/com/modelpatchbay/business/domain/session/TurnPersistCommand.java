package com.modelpatchbay.business.domain.session;

import com.modelpatchbay.business.domain.ticket.TicketFields;
import lombok.Data;

@Data
public class TurnPersistCommand {

    private String sessionId;
    private Integer turnId;
    private String userContent;
    private String action;
    private String issueType;
    private String reply;
    private String gatewayRequestId;
    private String businessTraceId;
    private String idempotencyKey;
    private boolean createTicket;
    private TicketFields ticketFields;
    private boolean handoff;
    private String handoffReason;
}
