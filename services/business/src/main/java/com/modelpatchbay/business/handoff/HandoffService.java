package com.modelpatchbay.business.handoff;

import com.modelpatchbay.business.handoff.model.HandoffEntity;
import com.modelpatchbay.business.shared.AuditActor;

public interface HandoffService {
    HandoffEntity request(
            String sessionId,
            Integer sourceTurnId,
            String reason,
            String idempotencyKey,
            String requestHash);

    HandoffEntity request(
            String sessionId,
            Integer sourceTurnId,
            String reason,
            String idempotencyKey,
            String requestHash,
            AuditActor actor);

    HandoffEntity latestForSession(String sessionId);
}
