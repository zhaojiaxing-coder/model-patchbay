package com.modelpatchbay.business.ticket.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.shared.AuditActor;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.BusinessIds;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.IdempotencySuffix;
import com.modelpatchbay.business.shared.UtcClock;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import com.modelpatchbay.business.ticket.model.TicketEntity.TicketStatus;
import com.modelpatchbay.business.ticket.model.TicketEventEntity.TicketEventType;
import com.modelpatchbay.business.ticket.model.TicketFields;
import com.modelpatchbay.business.ticket.persistence.TicketMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Component
@RequiredArgsConstructor
final class TicketDraftCreator {
    private final TicketMapper ticketMapper;
    private final TicketAudit audit;
    private final TicketFieldsCodec json;

    TicketEntity createDraft(
            String sessionId,
            Integer sourceTurnId,
            String issueType,
            String orderId,
            TicketFields fields,
            String operation,
            String idempotencyKey,
            String requestHash) {
        TicketEntity existing =
                ticketMapper.selectOne(
                        Wrappers.<TicketEntity>lambdaQuery()
                                .eq(TicketEntity::getSessionId, sessionId)
                                .eq(TicketEntity::getOperation, operation)
                                .eq(TicketEntity::getIdempotencyKey, idempotencyKey));
        if (existing != null) {
            return verifySameRequest(existing, requestHash);
        }
        if (orderId != null) {
            TicketEntity sameProblem =
                    ticketMapper.selectOne(
                            Wrappers.<TicketEntity>lambdaQuery()
                                    .eq(TicketEntity::getSessionId, sessionId)
                                    .eq(TicketEntity::getIssueType, issueType)
                                    .eq(TicketEntity::getOrderId, orderId));
            if (sameProblem != null) {
                return sameProblem;
            }
        }

        LocalDateTime now = UtcClock.now();
        TicketEntity ticket = new TicketEntity();
        ticket.setId(BusinessIds.newId());
        ticket.setSessionId(sessionId);
        ticket.setSourceTurnId(sourceTurnId);
        ticket.setStatus(TicketStatus.DRAFT.name());
        ticket.setOperation(operation);
        ticket.setIssueType(issueType);
        ticket.setOrderId(orderId);
        ticket.setFieldsJson(json.toJson(fields.toMap()));
        ticket.setMissingFieldsJson("[]");
        ticket.setRiskScore(BigDecimal.valueOf(0.5));
        ticket.setIdempotencyKey(idempotencyKey);
        ticket.setRequestHash(requestHash);
        ticket.setCreatedAt(now);
        ticket.setUpdatedAt(now);
        try {
            ticketMapper.insert(ticket);
        } catch (DuplicateKeyException exception) {
            // PostgreSQL has aborted this transaction. Let the caller retry in a fresh transaction.
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TICKET_CONFLICT, "ticket already exists");
        }
        audit.record(
                ticket.getId(),
                TicketEventType.CREATED.name(),
                AuditActor.SYSTEM.value(),
                null,
                TicketStatus.DRAFT.name(),
                sourceTurnId,
                fields.toMap(),
                idempotencyKey + IdempotencySuffix.CREATED);
        return ticket;
    }

    private TicketEntity verifySameRequest(TicketEntity ticket, String requestHash) {
        if (!ticket.getRequestHash().equals(requestHash)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT, "request hash mismatch");
        }
        return ticket;
    }
}
