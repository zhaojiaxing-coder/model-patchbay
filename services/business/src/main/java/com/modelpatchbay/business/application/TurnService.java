package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.session.*;

import com.modelpatchbay.business.common.BusinessException;
import com.modelpatchbay.business.infrastructure.gateway.GatewayException;
import com.modelpatchbay.business.common.IdempotencySuffix;
import com.modelpatchbay.business.common.Ids;
import com.modelpatchbay.business.common.Time;
import com.modelpatchbay.business.common.Values;
import com.modelpatchbay.business.domain.handoff.HandoffEntity;
import com.modelpatchbay.business.application.HandoffService;
import com.modelpatchbay.business.domain.intent.Action;
import com.modelpatchbay.business.api.session.SendMessageResponse;
import com.modelpatchbay.business.infrastructure.session.mapper.MessageMapper;
import com.modelpatchbay.business.infrastructure.session.mapper.SessionMapper;
import com.modelpatchbay.business.infrastructure.session.mapper.TurnMapper;
import com.modelpatchbay.business.domain.ticket.TicketEntity;
import com.modelpatchbay.business.domain.ticket.TicketOperation;
import com.modelpatchbay.business.application.TicketService;
import java.time.LocalDateTime;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class TurnService {

    private static final int STALE_PROCESSING_MINUTES = 2;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TurnMapper turnMapper;
    private final TicketService ticketService;
    private final HandoffService handoffService;
    private final ObjectMapper objectMapper;

    public TurnService(
            SessionMapper sessionMapper,
            MessageMapper messageMapper,
            TurnMapper turnMapper,
            TicketService ticketService,
            HandoffService handoffService,
            ObjectMapper objectMapper
    ) {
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
            String requestHash,
            String userContent
    ) {
        TurnClaim result = claim(sessionId, turnId, idempotencyKey, requestHash, userContent, true);
        if (!result.isReplay() && turnId > 1) {
            TurnEntity previous = turnMapper.find(sessionId, turnId - 1);
            if (previous != null && TurnStatus.COMPLETED.name().equals(previous.getStatus())) {
                var response = replay(previous);
                result.setPreviousFaqMiss(Action.CLARIFY.name().equals(response.getAction())
                        && com.modelpatchbay.business.domain.faq.FaqEvidencePolicy.NO_EVIDENCE.equals(response.getDecisionReason()));
            }
        }
        return result;
    }

    @Transactional
    public TurnClaim claimHandoff(String sessionId, Integer turnId, String key, String hash) {
        return claim(sessionId, turnId, key, hash, Values.HANDOFF_MESSAGE, false);
    }

    private TurnClaim claim(
            String sessionId, Integer turnId, String idempotencyKey,
            String requestHash, String userContent, boolean allowCorrection
    ) {
        SessionEntity session = sessionMapper.selectByIdForUpdate(sessionId);
        if (session == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "session not found");
        }

        TurnEntity byKey = turnMapper.findByIdempotencyKey(sessionId, idempotencyKey);
        if (byKey != null && !byKey.getTurnId().equals(turnId)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_CONFLICT",
                    "idempotency key belongs to another turn"
            );
        }

        TurnEntity existing = turnMapper.find(sessionId, turnId);
        if (existing != null) {
            return existingClaim(sessionId, existing, requestHash, idempotencyKey,
                    userContent, allowCorrection);
        }

        if (SessionStatus.WAITING_HUMAN.name().equals(session.getStatus())
                || SessionStatus.CLOSED.name().equals(session.getStatus())) {
            throw new BusinessException(HttpStatus.CONFLICT, "SESSION_NOT_ACTIVE", "session is waiting for human or closed");
        }

        int expectedTurn = (session.getCurrentTurnId() == null ? 0 : session.getCurrentTurnId()) + 1;
        if (turnId != expectedTurn) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "TURN_CONFLICT",
                    "turn_id must be " + expectedTurn
            );
        }
        if (turnId > 1) {
            TurnEntity previous = turnMapper.find(sessionId, turnId - 1);
            if (previous == null || !TurnStatus.COMPLETED.name().equals(previous.getStatus())) {
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        "TURN_ORDER_CONFLICT",
                        "previous turn is not completed"
                );
            }
        }

        LocalDateTime now = Time.now();
        TurnEntity turn = new TurnEntity();
        turn.setSessionId(sessionId);
        turn.setTurnId(turnId);
        turn.setIdempotencyKey(idempotencyKey);
        turn.setRequestHash(requestHash);
        turn.setClaimToken(Ids.newId());
        turn.setStatus(TurnStatus.PROCESSING.name());
        turn.setBusinessTraceId(Ids.newId());
        turn.setCreatedAt(now);
        turn.setUpdatedAt(now);
        int inserted = turnMapper.insert(turn);
        if (inserted == 0) {
            TurnEntity concurrent = turnMapper.find(sessionId, turnId);
            if (concurrent != null) {
                return existingClaim(sessionId, concurrent, requestHash, idempotencyKey,
                        userContent, allowCorrection);
            }
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "turn already exists"
            );
        }

        MessageEntity userMessage = new MessageEntity();
        userMessage.setId(Ids.newId());
        userMessage.setSessionId(sessionId);
        userMessage.setTurnId(turnId);
        userMessage.setRole(MessageRole.USER.value());
        userMessage.setContent(userContent);
        userMessage.setBusinessTraceId(turn.getBusinessTraceId());
        userMessage.setCreatedAt(now);
        messageMapper.insert(userMessage);

        session.setCurrentTurnId(turnId);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        TurnClaim claim = new TurnClaim();
        claim.setReplay(false);
        claim.setTurn(turn);
        return claim;
    }

    @Transactional
    public TurnPersistResult complete(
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
        assistantMessage.setAction(command.getAction());
        assistantMessage.setGatewayRequestId(command.getGatewayRequestId());
        assistantMessage.setBusinessTraceId(command.getBusinessTraceId());
        assistantMessage.setCreatedAt(now);
        messageMapper.insert(assistantMessage);

        TurnPersistResult result = new TurnPersistResult();
        result.setHandoffState(Values.NONE);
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
            result.setTicketCount(1);
            result.setTicketId(ticket.getId());
            result.setTicketFields(ticketService.toView(ticket).getFields());
            result.setSessionStatus(SessionStatus.WAITING_CONFIRM.name());
        } else if (command.isHandoff()) {
            HandoffEntity handoff = handoffService.request(
                    command.getSessionId(),
                    command.getTurnId(),
                    command.getHandoffReason(),
                    command.getIdempotencyKey() + IdempotencySuffix.HANDOFF,
                    requestHash,
                    com.modelpatchbay.business.domain.faq.FaqEvidencePolicy.NO_EVIDENCE.equals(command.getDecisionReason())
                            ? com.modelpatchbay.business.common.Actor.SYSTEM : com.modelpatchbay.business.common.Actor.USER
            );
            result.setHandoffState(handoff.getState());
            result.setSessionStatus(SessionStatus.WAITING_HUMAN.name());
        } else if (Action.CLARIFY.name().equals(command.getAction())) {
            result.setSessionStatus(SessionStatus.WAITING_USER.name());
        } else {
            result.setSessionStatus(SessionStatus.ACTIVE.name());
        }

        int currentRisk = session.getRiskStreak() == null ? 0 : session.getRiskStreak();
        session.setStatus(result.getSessionStatus());
        session.setRiskStreak(
                command.isHandoff() || command.isCreateTicket() ? currentRisk + 1 : 0
        );
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        SendMessageResponse response = new SendMessageResponse();
        response.setSessionId(command.getSessionId());
        response.setTurnId(command.getTurnId());
        response.setAction(command.getAction());
        response.setDecisionReason(command.getDecisionReason());
        response.setReply(command.getReply());
        response.setSources(command.getSources());
        response.setSessionStatus(result.getSessionStatus());
        response.setTicketCount(result.getTicketCount());
        response.setTicketId(result.getTicketId());
        response.setTicketFields(result.getTicketFields());
        response.setHandoffState(result.getHandoffState());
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
        return result;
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

    private TurnClaim existingClaim(
            String sessionId,
            TurnEntity turn,
            String requestHash,
            String idempotencyKey,
            String userContent,
            boolean allowCorrection
    ) {
        boolean changed = !turn.getRequestHash().equals(requestHash);
        boolean editable = allowCorrection && TurnStatus.FAILED.name().equals(turn.getStatus())
                && GatewayException.PAYMENT_CARD.equals(turn.getFailureCode());
        if (changed && !editable) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "request hash mismatch"
            );
        }
        if (TurnStatus.COMPLETED.name().equals(turn.getStatus())) {
            TurnClaim claim = new TurnClaim();
            claim.setReplay(true);
            claim.setTurn(turn);
            return claim;
        }

        LocalDateTime now = Time.now();
        if (TurnStatus.PROCESSING.name().equals(turn.getStatus())) {
            LocalDateTime staleBefore = now.minusMinutes(STALE_PROCESSING_MINUTES);
            if (turn.getUpdatedAt() != null && turn.getUpdatedAt().isBefore(staleBefore)) {
                String newToken = Ids.newId();
                int taken = turnMapper.takeoverStale(
                        sessionId,
                        turn.getTurnId(),
                        turn.getClaimToken(),
                        newToken,
                        now,
                        staleBefore
                );
                if (taken != 1) {
                    throw new BusinessException(
                            HttpStatus.CONFLICT, "TURN_IN_PROGRESS", "turn is processing"
                    );
                }
                turn.setClaimToken(newToken);
                turn.setUpdatedAt(now);
                TurnClaim claim = new TurnClaim();
                claim.setReplay(false);
                claim.setTurn(turn);
                return claim;
            }
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_IN_PROGRESS", "turn is processing"
            );
        }

        String newToken = Ids.newId();
        int reclaimed = turnMapper.reclaimFailed(
                sessionId,
                turn.getTurnId(),
                turn.getClaimToken(),
                newToken,
                requestHash,
                changed ? idempotencyKey : turn.getIdempotencyKey(),
                now
        );
        if (reclaimed != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_IN_PROGRESS", "turn is not reclaimable"
            );
        }
        if (changed) {
            if (messageMapper.replaceUserContent(sessionId, turn.getTurnId(), userContent) != 1) {
                throw new BusinessException(
                        HttpStatus.CONFLICT, "TURN_STATE_CONFLICT", "cannot replace user message"
                );
            }
            turn.setRequestHash(requestHash);
            turn.setIdempotencyKey(idempotencyKey);
        }
        turn.setGatewayRequestId(null);
        turn.setFailureCode(null);
        turn.setStatus(TurnStatus.PROCESSING.name());
        turn.setClaimToken(newToken);
        turn.setUpdatedAt(now);
        TurnClaim claim = new TurnClaim();
        claim.setReplay(false);
        claim.setTurn(turn);
        return claim;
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
