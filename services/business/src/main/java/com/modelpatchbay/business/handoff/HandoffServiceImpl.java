package com.modelpatchbay.business.handoff;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.handoff.model.HandoffEntity;
import com.modelpatchbay.business.handoff.model.HandoffEntity.HandoffState;
import com.modelpatchbay.business.handoff.model.HandoffEventEntity;
import com.modelpatchbay.business.handoff.model.HandoffEventEntity.HandoffEventType;
import com.modelpatchbay.business.handoff.persistence.HandoffEventMapper;
import com.modelpatchbay.business.handoff.persistence.HandoffMapper;
import com.modelpatchbay.business.shared.AuditActor;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.BusinessIds;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.UtcClock;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class HandoffServiceImpl implements HandoffService {

    private final HandoffMapper handoffMapper;
    private final HandoffEventMapper handoffEventMapper;

    @Transactional
    @Override
    public HandoffEntity request(
            String sessionId,
            Integer sourceTurnId,
            String reason,
            String idempotencyKey,
            String requestHash) {
        return request(
                sessionId, sourceTurnId, reason, idempotencyKey, requestHash, AuditActor.USER);
    }

    @Transactional
    @Override
    public HandoffEntity request(
            String sessionId,
            Integer sourceTurnId,
            String reason,
            String idempotencyKey,
            String requestHash,
            AuditActor actor) {
        HandoffEntity existing =
                handoffMapper.selectOne(
                        Wrappers.<HandoffEntity>lambdaQuery()
                                .eq(HandoffEntity::getSessionId, sessionId)
                                .eq(HandoffEntity::getIdempotencyKey, idempotencyKey));
        if (existing != null) {
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        ErrorCode.IDEMPOTENCY_CONFLICT,
                        "request hash mismatch");
            }
            return existing;
        }

        LocalDateTime now = UtcClock.now();
        HandoffEntity handoff = new HandoffEntity();
        handoff.setId(BusinessIds.newId());
        handoff.setSessionId(sessionId);
        handoff.setSourceTurnId(sourceTurnId);
        handoff.setState(HandoffState.REQUESTED.name());
        handoff.setReason(reason);
        handoff.setIdempotencyKey(idempotencyKey);
        handoff.setRequestHash(requestHash);
        handoff.setCreatedAt(now);
        handoff.setUpdatedAt(now);
        handoffMapper.insert(handoff);
        insertEvent(
                handoff.getId(),
                HandoffEventType.REQUESTED.name(),
                null,
                handoff.getState(),
                actor);
        return handoff;
    }

    @Override
    public HandoffEntity latestForSession(String sessionId) {
        List<HandoffEntity> items =
                handoffMapper.selectList(
                        Wrappers.<HandoffEntity>lambdaQuery()
                                .eq(HandoffEntity::getSessionId, sessionId)
                                .orderByDesc(HandoffEntity::getCreatedAt)
                                .orderByDesc(HandoffEntity::getId));
        return items.isEmpty() ? null : items.get(0);
    }

    private void insertEvent(
            String handoffId,
            String eventType,
            String fromState,
            String toState,
            AuditActor actor) {
        HandoffEventEntity event = new HandoffEventEntity();
        event.setId(BusinessIds.newId());
        event.setHandoffId(handoffId);
        event.setEventType(eventType);
        event.setActor(actor.value());
        event.setFromState(fromState);
        event.setToState(toState);
        event.setCreatedAt(UtcClock.now());
        handoffEventMapper.insert(event);
    }
}
