package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.application.TurnTransactionService.CompleteTurnCommand;
import com.modelpatchbay.business.conversation.application.TurnTransactionService.TurnClaimResult;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageEntity.MessageRole;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.model.TurnEntity.TurnStatus;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.conversation.persistence.SessionMapper;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.faq.model.FaqEvidencePolicy;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.BusinessIds;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.UtcClock;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class TurnTransactionServiceImpl implements TurnTransactionService {

    private final TurnClaimHandler claims;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TurnMapper turnMapper;
    private final TurnSideEffects effects;
    private final ObjectMapper objectMapper;

    @Transactional
    @Override
    public TurnClaimResult claim(
            String sessionId, Integer turnId, String idempotencyKey, String userContent) {
        TurnClaimResult result =
                claims.claim(
                        sessionId,
                        turnId,
                        idempotencyKey,
                        TurnIdentity.message(turnId, userContent));
        if (!result.isReplay() && turnId > 1) {
            TurnEntity previous = turnMapper.find(sessionId, turnId - 1);
            if (previous != null && TurnStatus.COMPLETED.name().equals(previous.getStatus())) {
                var response = replay(previous);
                if (IntentAction.CLARIFY.name().equals(response.getAction())
                        && FaqEvidencePolicy.NO_EVIDENCE
                                .value()
                                .equals(response.getDecisionReason())) {
                    return new TurnClaimResult(result.getTurn(), false, true);
                }
            }
        }
        return result;
    }

    @Transactional
    @Override
    public TurnClaimResult claimHandoff(
            String sessionId, Integer turnId, String key, String reason) {
        return claims.claim(sessionId, turnId, key, TurnIdentity.handoff(turnId, reason));
    }

    @Transactional
    @Override
    public SendMessageResponse complete(
            CompleteTurnCommand command, String requestHash, String claimToken) {
        SessionEntity session = sessionMapper.selectByIdForUpdate(command.getSessionId());
        if (session == null) {
            throw new BusinessException(
                    HttpStatus.NOT_FOUND, ErrorCode.SESSION_NOT_FOUND, "session not found");
        }
        TurnEntity turn = turnMapper.find(command.getSessionId(), command.getTurnId());
        if (turn == null || !TurnStatus.PROCESSING.name().equals(turn.getStatus())) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TURN_STATE_CONFLICT, "turn is not processing");
        }
        if (!turn.getRequestHash().equals(requestHash)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT, "request hash mismatch");
        }
        if (!claimToken.equals(turn.getClaimToken())) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TURN_CLAIM_LOST, "turn claim token mismatch");
        }

        LocalDateTime now = UtcClock.now();
        MessageEntity assistantMessage = new MessageEntity();
        assistantMessage.setId(BusinessIds.newId());
        assistantMessage.setSessionId(command.getSessionId());
        assistantMessage.setTurnId(command.getTurnId());
        assistantMessage.setRole(MessageRole.ASSISTANT.value());
        assistantMessage.setContent(command.getReply());
        assistantMessage.setAction(command.getAction().name());
        assistantMessage.setGatewayRequestId(command.getGatewayRequestId());
        assistantMessage.setBusinessTraceId(command.getBusinessTraceId());
        assistantMessage.setCreatedAt(now);
        messageMapper.insert(assistantMessage);

        SendMessageResponse response = effects.apply(command, requestHash);
        int currentRisk = session.getRiskStreak() == null ? 0 : session.getRiskStreak();
        session.setStatus(response.getSessionStatus());
        session.setRiskStreak(
                command.isHandoff() || command.isCreateTicket() ? currentRisk + 1 : 0);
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
                    HttpStatus.CONFLICT, ErrorCode.TURN_CLAIM_LOST, "turn was taken over");
        }
        return response;
    }

    @Override
    public void fail(String sessionId, Integer turnId, String claimToken) {
        turnMapper.fail(sessionId, turnId, claimToken, null, null, UtcClock.now());
    }

    @Override
    public void failPaymentCard(TurnEntity turn, String requestId) {
        turnMapper.fail(
                turn.getSessionId(),
                turn.getTurnId(),
                turn.getClaimToken(),
                GatewayException.PAYMENT_CARD,
                requestId,
                UtcClock.now());
    }

    @Override
    public SendMessageResponse replay(TurnEntity turn) {
        if (turn.getResponseJson() == null || turn.getResponseJson().isBlank()) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    ErrorCode.TURN_NOT_REPLAYABLE,
                    "turn has no stored response");
        }
        try {
            return objectMapper.readValue(turn.getResponseJson(), SendMessageResponse.class);
        } catch (JacksonException exception) {
            throw new BusinessException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    ErrorCode.TURN_REPLAY_INVALID,
                    "stored response is invalid");
        }
    }

    private String toJson(SendMessageResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JacksonException exception) {
            throw new BusinessException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    ErrorCode.TURN_RESPONSE_SERIALIZATION_FAILED,
                    "cannot serialize turn response");
        }
    }
}
