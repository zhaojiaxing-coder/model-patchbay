package com.modelpatchbay.business.ticket.application;

import com.modelpatchbay.business.ticket.contract.TicketContract.TicketDecisionRequest;
import com.modelpatchbay.business.ticket.contract.TicketContract.TicketView;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import com.modelpatchbay.business.ticket.model.TicketFields;

import java.util.List;

public interface TicketService {
    TicketEntity createDraft(
            String sessionId,
            Integer sourceTurnId,
            String issueType,
            String orderId,
            TicketFields fields,
            String operation,
            String idempotencyKey,
            String requestHash);

    TicketEntity get(String ticketId);

    List<TicketEntity> listBySession(String sessionId);

    TicketEntity confirm(String ticketId, TicketDecisionRequest request);

    TicketEntity cancel(String ticketId, TicketDecisionRequest request);

    TicketView toView(TicketEntity ticket);
}
