package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.application.TurnTransactionService.TurnClaimResult;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageEntity.MessageRole;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import com.modelpatchbay.business.conversation.model.SessionEntity.SessionStatus;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.model.TurnEntity.TurnStatus;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.conversation.persistence.SessionMapper;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.BusinessIds;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.UtcClock;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Component
@RequiredArgsConstructor
final class TurnClaimHandler {
    private static final int STALE_PROCESSING_MINUTES = 2;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TurnMapper turnMapper;

    // Runs inside the public TurnTransactionService transaction, including retries and takeover.
    TurnClaimResult claim(
            String sessionId, Integer turnId, String idempotencyKey, TurnIdentity identity) {
        SessionEntity session = sessionMapper.selectByIdForUpdate(sessionId);
        if (session == null) {
            throw new BusinessException(
                    HttpStatus.NOT_FOUND, ErrorCode.SESSION_NOT_FOUND, "session not found");
        }

        TurnEntity byKey = turnMapper.findByIdempotencyKey(sessionId, idempotencyKey);
        if (byKey != null && !byKey.getTurnId().equals(turnId)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    ErrorCode.IDEMPOTENCY_CONFLICT,
                    "idempotency key belongs to another turn");
        }

        TurnEntity existing = turnMapper.find(sessionId, turnId);
        if (existing != null) {
            return existingClaim(sessionId, existing, identity, idempotencyKey);
        }

        if (SessionStatus.WAITING_HUMAN.name().equals(session.getStatus())
                || SessionStatus.CLOSED.name().equals(session.getStatus())) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    ErrorCode.SESSION_NOT_ACTIVE,
                    "session is waiting for human or closed");
        }

        int expectedTurn =
                (session.getCurrentTurnId() == null ? 0 : session.getCurrentTurnId()) + 1;
        if (turnId != expectedTurn) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    ErrorCode.TURN_CONFLICT,
                    "turn_id must be " + expectedTurn);
        }
        if (turnId > 1) {
            TurnEntity previous = turnMapper.find(sessionId, turnId - 1);
            if (previous == null || !TurnStatus.COMPLETED.name().equals(previous.getStatus())) {
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        ErrorCode.TURN_ORDER_CONFLICT,
                        "previous turn is not completed");
            }
        }

        LocalDateTime now = UtcClock.now();
        TurnEntity turn = new TurnEntity();
        turn.setSessionId(sessionId);
        turn.setTurnId(turnId);
        turn.setIdempotencyKey(idempotencyKey);
        turn.setRequestHash(identity.getHash());
        turn.setClaimToken(BusinessIds.newId());
        turn.setStatus(TurnStatus.PROCESSING.name());
        turn.setBusinessTraceId(BusinessIds.newId());
        turn.setCreatedAt(now);
        turn.setUpdatedAt(now);
        int inserted = turnMapper.insert(turn);
        if (inserted == 0) {
            TurnEntity concurrent = turnMapper.find(sessionId, turnId);
            if (concurrent != null) {
                return existingClaim(sessionId, concurrent, identity, idempotencyKey);
            }
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT, "turn already exists");
        }

        MessageEntity userMessage = new MessageEntity();
        userMessage.setId(BusinessIds.newId());
        userMessage.setSessionId(sessionId);
        userMessage.setTurnId(turnId);
        userMessage.setRole(MessageRole.USER.value());
        userMessage.setContent(identity.getContent());
        userMessage.setBusinessTraceId(turn.getBusinessTraceId());
        userMessage.setCreatedAt(now);
        messageMapper.insert(userMessage);

        session.setCurrentTurnId(turnId);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        return TurnClaimResult.claimed(turn);
    }

    private TurnClaimResult existingClaim(
            String sessionId, TurnEntity turn, TurnIdentity identity, String idempotencyKey) {
        boolean legacyMatch =
                identity.getLegacyHash().equals(turn.getRequestHash())
                        && identity.getContent()
                                .equals(messageMapper.userContent(sessionId, turn.getTurnId()));
        boolean changed = !legacyMatch && !identity.getHash().equals(turn.getRequestHash());
        boolean editable =
                identity.isAllowCorrection()
                        && TurnStatus.FAILED.name().equals(turn.getStatus())
                        && GatewayException.PAYMENT_CARD.equals(turn.getFailureCode());
        if (changed && !editable) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT, "request hash mismatch");
        }
        if (TurnStatus.COMPLETED.name().equals(turn.getStatus())) {
            return TurnClaimResult.replay(turn);
        }

        LocalDateTime now = UtcClock.now();
        if (TurnStatus.PROCESSING.name().equals(turn.getStatus())) {
            return takeOverExpiredTurn(sessionId, turn, now);
        }

        String newToken = BusinessIds.newId();
        int reclaimed =
                turnMapper.reclaimFailed(
                        sessionId,
                        turn.getTurnId(),
                        turn.getClaimToken(),
                        newToken,
                        changed ? identity.getHash() : turn.getRequestHash(),
                        changed ? idempotencyKey : turn.getIdempotencyKey(),
                        now);
        if (reclaimed != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TURN_IN_PROGRESS, "turn is not reclaimable");
        }
        if (changed) {
            if (messageMapper.replaceUserContent(sessionId, turn.getTurnId(), identity.getContent())
                    != 1) {
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        ErrorCode.TURN_STATE_CONFLICT,
                        "cannot replace user message");
            }
            turn.setRequestHash(identity.getHash());
            turn.setIdempotencyKey(idempotencyKey);
        }
        turn.setGatewayRequestId(null);
        turn.setFailureCode(null);
        turn.setStatus(TurnStatus.PROCESSING.name());
        turn.setClaimToken(newToken);
        turn.setUpdatedAt(now);
        return TurnClaimResult.claimed(turn);
    }

    private TurnClaimResult takeOverExpiredTurn(
            String sessionId, TurnEntity turn, LocalDateTime now) {
        LocalDateTime staleBefore = now.minusMinutes(STALE_PROCESSING_MINUTES);
        String newToken = BusinessIds.newId();
        if (turn.getUpdatedAt() == null
                || !turn.getUpdatedAt().isBefore(staleBefore)
                || turnMapper.takeoverStale(
                                sessionId,
                                turn.getTurnId(),
                                turn.getClaimToken(),
                                newToken,
                                now,
                                staleBefore)
                        != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TURN_IN_PROGRESS, "turn is processing");
        }
        turn.setClaimToken(newToken);
        turn.setUpdatedAt(now);
        return TurnClaimResult.claimed(turn);
    }
}
