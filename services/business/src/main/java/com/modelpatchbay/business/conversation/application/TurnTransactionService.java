package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.faq.model.FaqEvidence.FaqSource;
import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.ticket.model.TicketFields;

import lombok.Data;
import lombok.Value;

import java.util.List;

public interface TurnTransactionService {
    TurnClaimResult claim(
            String sessionId, Integer turnId, String idempotencyKey, String userContent);

    TurnClaimResult claimHandoff(String sessionId, Integer turnId, String key, String reason);

    SendMessageResponse complete(
            CompleteTurnCommand command, String requestHash, String claimToken);

    void fail(String sessionId, Integer turnId, String claimToken);

    void failPaymentCard(TurnEntity turn, String requestId);

    SendMessageResponse replay(TurnEntity turn);

    @Value
    class TurnClaimResult {
        TurnEntity turn;
        boolean replay;
        boolean previousFaqMiss;

        public static TurnClaimResult claimed(TurnEntity turn) {
            return new TurnClaimResult(turn, false, false);
        }

        public static TurnClaimResult replay(TurnEntity turn) {
            return new TurnClaimResult(turn, true, false);
        }
    }

    @Data
    class CompleteTurnCommand {

        private List<FaqSource> sources = List.of();
        private String sessionId;
        private Integer turnId;
        private IntentAction action;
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
            return action == IntentAction.DRAFT_TICKET;
        }

        public boolean isHandoff() {
            return action == IntentAction.HANDOFF;
        }
    }
}
