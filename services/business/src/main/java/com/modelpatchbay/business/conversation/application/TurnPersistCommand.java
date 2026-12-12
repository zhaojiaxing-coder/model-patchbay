package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.faq.model.FaqSource;
import com.modelpatchbay.business.intent.Action;
import com.modelpatchbay.business.ticket.model.TicketFields;
import java.util.List;
import lombok.Data;

@Data
public class TurnPersistCommand {

    private List<FaqSource> sources = List.of();
    private String sessionId;
    private Integer turnId;
    private Action action;
    private String decisionReason;
    private String issueType;
    private String reply;
    private String gatewayRequestId;
    private String businessTraceId;
    private String idempotencyKey;
    private TicketFields ticketFields;
    private String handoffReason;
    private boolean manualHandoff;

    public boolean isCreateTicket() {
        return action == Action.DRAFT_TICKET;
    }

    public boolean isHandoff() {
        return action == Action.HANDOFF;
    }
}
