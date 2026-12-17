package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.application.TurnTransactionService.CompleteTurnCommand;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.HandoffDefaults;
import com.modelpatchbay.business.conversation.model.SessionEntity.SessionStatus;
import com.modelpatchbay.business.faq.model.FaqEvidencePolicy;
import com.modelpatchbay.business.handoff.HandoffService;
import com.modelpatchbay.business.handoff.model.HandoffEntity;
import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.shared.AuditActor;
import com.modelpatchbay.business.shared.IdempotencySuffix;
import com.modelpatchbay.business.ticket.application.TicketService;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import com.modelpatchbay.business.ticket.model.TicketEntity.TicketOperation;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
final class TurnSideEffects {
    private final TicketService ticketService;
    private final HandoffService handoffService;

    SendMessageResponse apply(CompleteTurnCommand command, String requestHash) {
        SendMessageResponse response = new SendMessageResponse();
        response.setHandoffState(HandoffDefaults.NONE);
        if (command.isCreateTicket() && command.getTicketFields() != null) {
            TicketEntity ticket =
                    ticketService.createDraft(
                            command.getSessionId(),
                            command.getTurnId(),
                            command.getIssueType(),
                            command.getTicketFields().getOrderId(),
                            command.getTicketFields(),
                            TicketOperation.TICKET.value(),
                            command.getIdempotencyKey() + IdempotencySuffix.TICKET,
                            requestHash);
            response.setTicketCount(1);
            response.setTicketId(ticket.getId());
            response.setTicketFields(ticketService.toView(ticket).getFields());
            response.setSessionStatus(SessionStatus.WAITING_CONFIRM.name());
        } else if (command.isHandoff()) {
            HandoffEntity handoff =
                    handoffService.request(
                            command.getSessionId(),
                            command.getTurnId(),
                            command.getHandoffReason(),
                            command.getIdempotencyKey() + IdempotencySuffix.HANDOFF,
                            requestHash,
                            FaqEvidencePolicy.NO_EVIDENCE
                                            .value()
                                            .equals(command.getDecisionReason())
                                    ? AuditActor.SYSTEM
                                    : AuditActor.USER);
            if (command.isManualHandoff()) {
                response.setTicketCount(ticketService.listBySession(command.getSessionId()).size());
            }
            response.setHandoffState(handoff.getState());
            response.setSessionStatus(SessionStatus.WAITING_HUMAN.name());
        } else if (command.getAction() == IntentAction.CLARIFY) {
            response.setSessionStatus(SessionStatus.WAITING_USER.name());
        } else {
            response.setSessionStatus(SessionStatus.ACTIVE.name());
        }

        return response;
    }
}
