package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageRole;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import com.modelpatchbay.business.conversation.model.SessionStatus;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.conversation.model.TurnStatus;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.conversation.persistence.SessionMapper;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.Ids;
import com.modelpatchbay.business.shared.Time;
import java.time.LocalDateTime;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class TurnClaims {
    private static final int STALE_PROCESSING_MINUTES = 2;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TurnMapper turnMapper;

    TurnClaims(SessionMapper sessionMapper, MessageMapper messageMapper, TurnMapper turnMapper) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.turnMapper = turnMapper;
    }

    // Runs inside the public TurnService transaction, including retries and takeover.
    TurnClaim claim(
            String sessionId, Integer turnId, String idempotencyKey,
            TurnIdentity identity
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
            return existingClaim(sessionId, existing, identity, idempotencyKey);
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
        turn.setRequestHash(identity.hash());
        turn.setClaimToken(Ids.newId());
        turn.setStatus(TurnStatus.PROCESSING.name());
        turn.setBusinessTraceId(Ids.newId());
        turn.setCreatedAt(now);
        turn.setUpdatedAt(now);
        int inserted = turnMapper.insert(turn);
        if (inserted == 0) {
            TurnEntity concurrent = turnMapper.find(sessionId, turnId);
            if (concurrent != null) {
                return existingClaim(sessionId, concurrent, identity, idempotencyKey);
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
        userMessage.setContent(identity.content());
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

    private TurnClaim existingClaim(
            String sessionId,
            TurnEntity turn,
            TurnIdentity identity,
            String idempotencyKey
    ) {
        boolean legacyMatch = identity.legacyHash().equals(turn.getRequestHash())
                && identity.content().equals(messageMapper.userContent(sessionId, turn.getTurnId()));
        boolean changed = !legacyMatch && !identity.hash().equals(turn.getRequestHash());
        boolean editable = identity.allowCorrection() && TurnStatus.FAILED.name().equals(turn.getStatus())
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
                changed ? identity.hash() : turn.getRequestHash(),
                changed ? idempotencyKey : turn.getIdempotencyKey(),
                now
        );
        if (reclaimed != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "TURN_IN_PROGRESS", "turn is not reclaimable"
            );
        }
        if (changed) {
            if (messageMapper.replaceUserContent(sessionId, turn.getTurnId(), identity.content()) != 1) {
                throw new BusinessException(
                        HttpStatus.CONFLICT, "TURN_STATE_CONFLICT", "cannot replace user message"
                );
            }
            turn.setRequestHash(identity.hash());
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
}
