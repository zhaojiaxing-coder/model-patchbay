package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageRole;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import com.modelpatchbay.business.conversation.model.SessionStatus;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.model.TurnStatus;
import com.modelpatchbay.business.conversation.model.Values;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.conversation.persistence.SessionMapper;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.faq.model.FaqEvidencePolicy;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.handoff.HandoffService;
import com.modelpatchbay.business.handoff.model.HandoffEntity;
import com.modelpatchbay.business.intent.Action;
import com.modelpatchbay.business.shared.Actor;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.IdempotencySuffix;
import com.modelpatchbay.business.shared.Ids;
import com.modelpatchbay.business.shared.Time;
import com.modelpatchbay.business.ticket.application.TicketService;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import com.modelpatchbay.business.ticket.model.TicketOperation;
import java.time.LocalDateTime;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class TurnService {

    private final TurnClaims claims;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TurnMapper turnMapper;
    private final TicketService ticketService;
    private final HandoffService handoffService;
    private final ObjectMapper objectMapper;

    public TurnService(
            TurnClaims claims,
            SessionMapper sessionMapper,
            MessageMapper messageMapper,
            TurnMapper turnMapper,
            TicketService ticketService,
            HandoffService handoffService,
            ObjectMapper objectMapper
    ) {
        this.claims = claims;
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.turnMapper = turnMapper;
        this.ticketService = ticketService;
        this.handoffService = handoffService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public TurnClaim claim(
            String sessionId,
            Integer turnId,
            String idempotencyKey,
            String userContent
    ) {
        TurnClaim result = claims.claim(sessionId, turnId, idempotencyKey, TurnIdentity.message(turnId, userContent));
        if (!result.isReplay() && turnId > 1) {
            TurnEntity previous = turnMapper.find(sessionId, turnId - 1);
            if (previous != null && TurnStatus.COMPLETED.name().equals(previous.getStatus())) {
                var response = replay(previous);
                result.setPreviousFaqMiss(Action.CLARIFY.name().equals(response.getAction())
                        && FaqEvidencePolicy.NO_EVIDENCE.equals(response.getDecisionReason()));
            }
        }
        return result;
    }

    @Transactional
    public TurnClaim claimHandoff(String sessionId, Integer turnId, String key, String reason) {
        return claims.claim(sessionId, turnId, key, TurnIdentity.handoff(turnId, reason));
    }

    @Transactional
    public SendMessageResponse complete(
            TurnPersistCommand command,
            String requestHash,
            String claimToken
    ) {
        SessionEntity session = sessionMapper.selectByIdForUpdate(command.getSessionId());
        if (session == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "session not found");
        }
        TurnEntity turn = turnMapper.find(command.getSessionId(), command.getTurnId());
        if (turn == null || !TurnStatus.PROCESSING.name().equals(turn.getStatus())) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_STATE_CONFLICT", "turn is not processing"
            );
        }
        if (!turn.getRequestHash().equals(requestHash)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "request hash mismatch"
            );
        }
        if (!claimToken.equals(turn.getClaimToken())) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_CLAIM_LOST", "turn claim token mismatch"
            );
        }

        LocalDateTime now = Time.now();
        MessageEntity assistantMessage = new MessageEntity();
        assistantMessage.setId(Ids.newId());
        assistantMessage.setSessionId(command.getSessionId());
        assistantMessage.setTurnId(command.getTurnId());
        assistantMessage.setRole(MessageRole.ASSISTANT.value());
        assistantMessage.setContent(command.getReply());
        assistantMessage.setAction(command.getAction().name());
        assistantMessage.setGatewayRequestId(command.getGatewayRequestId());
        assistantMessage.setBusinessTraceId(command.getBusinessTraceId());
        assistantMessage.setCreatedAt(now);
        messageMapper.insert(assistantMessage);

        SendMessageResponse response = new SendMessageResponse();
        response.setHandoffState(Values.NONE);
        if (command.isCreateTicket() && command.getTicketFields() != null) {
            TicketEntity ticket = ticketService.createDraft(
                    command.getSessionId(),
                    command.getTurnId(),
                    command.getIssueType(),
                    command.getTicketFields().getOrderId(),
                    command.getTicketFields(),
                    TicketOperation.TICKET.value(),
                    command.getIdempotencyKey() + IdempotencySuffix.TICKET,
                    requestHash
            );
            response.setTicketCount(1);
            response.setTicketId(ticket.getId());
            response.setTicketFields(ticketService.toView(ticket).getFields());
            response.setSessionStatus(SessionStatus.WAITING_CONFIRM.name());
        } else if (command.isHandoff()) {
            HandoffEntity handoff = handoffService.request(
                    command.getSessionId(),
                    command.getTurnId(),
                    command.getHandoffReason(),
                    command.getIdempotencyKey() + IdempotencySuffix.HANDOFF,
                    requestHash,
                    FaqEvidencePolicy.NO_EVIDENCE.equals(command.getDecisionReason())
                            ? Actor.SYSTEM : Actor.USER
            );
            if (command.isManualHandoff()) {
                response.setTicketCount(ticketService.listBySession(command.getSessionId()).size());
            }
            response.setHandoffState(handoff.getState());
            response.setSessionStatus(SessionStatus.WAITING_HUMAN.name());
        } else if (command.getAction() == Action.CLARIFY) {
            response.setSessionStatus(SessionStatus.WAITING_USER.name());
        } else {
            response.setSessionStatus(SessionStatus.ACTIVE.name());
        }

        int currentRisk = session.getRiskStreak() == null ? 0 : session.getRiskStreak();
        session.setStatus(response.getSessionStatus());
        session.setRiskStreak(
                command.isHandoff() || command.isCreateTicket() ? currentRisk + 1 : 0
        );
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        response.setSessionId(command.getSessionId());
        response.setTurnId(command.getTurnId());
        response.setAction(command.getAction().name());
        response.setDecisionReason(command.getDecisionReason());
        response.setReply(command.getReply());
        response.setSources(command.getSources());
        response.setBusinessTraceId(command.getBusinessTraceId());
        response.setGatewayRequestId(command.getGatewayRequestId());

        turn.setStatus(TurnStatus.COMPLETED.name());
        turn.setGatewayRequestId(command.getGatewayRequestId());
        turn.setResponseJson(toJson(response));
        turn.setUpdatedAt(now);
        int updated = turnMapper.complete(turn);
        if (updated != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_CLAIM_LOST", "turn was taken over"
            );
        }
        return response;
    }

    public void fail(String sessionId, Integer turnId, String claimToken) {
        turnMapper.fail(sessionId, turnId, claimToken, null, null, Time.now());
    }

    public void failPaymentCard(TurnEntity turn, String requestId) {
        turnMapper.fail(turn.getSessionId(), turn.getTurnId(), turn.getClaimToken(),
                GatewayException.PAYMENT_CARD, requestId, Time.now());
    }

    public SendMessageResponse replay(TurnEntity turn) {
        if (turn.getResponseJson() == null || turn.getResponseJson().isBlank()) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_NOT_REPLAYABLE", "turn has no stored response"
            );
        }
        try {
            return objectMapper.readValue(turn.getResponseJson(), SendMessageResponse.class);
        } catch (JacksonException exception) {
            throw new BusinessException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "TURN_REPLAY_INVALID",
                    "stored response is invalid"
            );
        }
    }

    private String toJson(SendMessageResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JacksonException exception) {
            throw new BusinessException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "TURN_RESPONSE_SERIALIZATION_FAILED",
                    "cannot serialize turn response"
            );
        }
    }
}
