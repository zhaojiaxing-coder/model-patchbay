package com.modelpatchbay.business.ticket.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.shared.Actor;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.IdempotencySuffix;
import com.modelpatchbay.business.shared.Ids;
import com.modelpatchbay.business.shared.Time;
import com.modelpatchbay.business.ticket.contract.TicketDecisionRequest;
import com.modelpatchbay.business.ticket.contract.TicketView;
import com.modelpatchbay.business.ticket.model.FieldNames;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import com.modelpatchbay.business.ticket.model.TicketEventType;
import com.modelpatchbay.business.ticket.model.TicketFields;
import com.modelpatchbay.business.ticket.model.TicketStatus;
import com.modelpatchbay.business.ticket.persistence.TicketMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class TicketService {

    private final TicketMapper ticketMapper;
    private final TicketAudit audit;
    private final TicketFieldPolicy policy;
    private final ObjectMapper objectMapper;

    public TicketService(
            TicketMapper ticketMapper,
            TicketAudit audit,
            TicketFieldPolicy policy,
            ObjectMapper objectMapper
    ) {
        this.ticketMapper = ticketMapper;
        this.audit = audit;
        this.policy = policy;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public TicketEntity createDraft(
            String sessionId,
            Integer sourceTurnId,
            String issueType,
            String orderId,
            TicketFields fields,
            String operation,
            String idempotencyKey,
            String requestHash
    ) {
        TicketEntity existing = ticketMapper.selectOne(
                Wrappers.<TicketEntity>lambdaQuery()
                        .eq(TicketEntity::getSessionId, sessionId)
                        .eq(TicketEntity::getOperation, operation)
                        .eq(TicketEntity::getIdempotencyKey, idempotencyKey)
        );
        if (existing != null) {
            return verifySameRequest(existing, requestHash);
        }
        if (orderId != null) {
            TicketEntity sameProblem = ticketMapper.selectOne(
                    Wrappers.<TicketEntity>lambdaQuery()
                            .eq(TicketEntity::getSessionId, sessionId)
                            .eq(TicketEntity::getIssueType, issueType)
                            .eq(TicketEntity::getOrderId, orderId)
            );
            if (sameProblem != null) {
                return sameProblem;
            }
        }

        LocalDateTime now = Time.now();
        TicketEntity ticket = new TicketEntity();
        ticket.setId(Ids.newId());
        ticket.setSessionId(sessionId);
        ticket.setSourceTurnId(sourceTurnId);
        ticket.setStatus(TicketStatus.DRAFT.name());
        ticket.setOperation(operation);
        ticket.setIssueType(issueType);
        ticket.setOrderId(orderId);
        ticket.setFieldsJson(toJson(fields.toMap()));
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
                    HttpStatus.CONFLICT, "TICKET_CONFLICT", "ticket already exists"
            );
        }
        audit.record(
                ticket.getId(),
                TicketEventType.CREATED.name(),
                Actor.SYSTEM.value(),
                null,
                TicketStatus.DRAFT.name(),
                sourceTurnId,
                fields.toMap(),
                idempotencyKey + IdempotencySuffix.CREATED
        );
        return ticket;
    }

    public TicketEntity get(String ticketId) {
        TicketEntity ticket = ticketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "TICKET_NOT_FOUND", "ticket not found");
        }
        return ticket;
    }

    public List<TicketEntity> listBySession(String sessionId) {
        return ticketMapper.selectList(
                Wrappers.<TicketEntity>lambdaQuery()
                        .eq(TicketEntity::getSessionId, sessionId)
                        .orderByAsc(TicketEntity::getCreatedAt)
                        .orderByAsc(TicketEntity::getId)
        );
    }

    @Transactional
    public TicketEntity confirm(String ticketId, TicketDecisionRequest request) {
        return transition(ticketId, TicketStatus.CONFIRMED, request);
    }

    @Transactional
    public TicketEntity cancel(String ticketId, TicketDecisionRequest request) {
        return transition(ticketId, TicketStatus.CANCELLED, request);
    }

    public TicketView toView(TicketEntity ticket) {
        TicketView view = new TicketView();
        view.setId(ticket.getId());
        view.setSessionId(ticket.getSessionId());
        view.setSourceTurnId(ticket.getSourceTurnId());
        view.setStatus(ticket.getStatus());
        view.setFields(fromJson(ticket.getFieldsJson()));
        view.setMissingFields(List.of());
        view.setCreatedAt(ticket.getCreatedAt());
        view.setUpdatedAt(ticket.getUpdatedAt());
        return view;
    }

    private TicketEntity transition(
            String ticketId,
            TicketStatus target,
            TicketDecisionRequest request
    ) {
        TicketEntity ticket = ticketMapper.findForUpdate(ticketId);
        if (ticket == null) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "TICKET_NOT_FOUND", "ticket not found");
        }
        Map<String, Object> supplied = request == null || request.getFields() == null
                ? Map.of() : request.getFields();
        String idempotencyKey = request != null && request.getIdempotencyKey() != null
                ? request.getIdempotencyKey()
                : ticketId + ":" + target.name();
        if (idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "invalid idempotency key");
        }
        if (audit.isReplay(ticketId, target, idempotencyKey, supplied)) {
            return ticket;
        }
        LocalDateTime now = Time.now();
        var update = Wrappers.<TicketEntity>lambdaUpdate()
                .eq(TicketEntity::getId, ticketId)
                .eq(TicketEntity::getStatus, TicketStatus.DRAFT.name())
                .set(TicketEntity::getStatus, target.name())
                .set(TicketEntity::getUpdatedAt, now);
        Map<String, Object> fields = fromJson(ticket.getFieldsJson());
        if (target == TicketStatus.CONFIRMED) {
            fields = policy.merge(fields, supplied);
            update.set(TicketEntity::getFieldsJson, toJson(fields))
                    .set(TicketEntity::getOrderId, fields.get(FieldNames.ORDER_ID))
                    .set(TicketEntity::getIssueType, fields.get(FieldNames.ISSUE_TYPE));
        }
        int updated;
        try {
            updated = ticketMapper.update(null, update);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(HttpStatus.CONFLICT, "TICKET_CONFLICT", "ticket already exists");
        }
        if (updated != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "TICKET_STATE_CONFLICT",
                    "ticket is not in DRAFT"
            );
        }

        audit.record(
                ticketId,
                target == TicketStatus.CONFIRMED
                        ? TicketEventType.CONFIRMED.name()
                        : TicketEventType.CANCELLED.name(),
                Actor.USER.value(),
                TicketStatus.DRAFT.name(),
                target.name(),
                ticket.getSourceTurnId(),
                Map.of("status", target.name(), "fields", fields, "request_fields", supplied),
                idempotencyKey
        );
        return get(ticketId);
    }

    private TicketEntity verifySameRequest(TicketEntity ticket, String requestHash) {
        if (!ticket.getRequestHash().equals(requestHash)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "request hash mismatch"
            );
        }
        return ticket;
    }

    private String toJson(Map<String, Object> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot serialize ticket fields", exception);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot parse ticket fields", exception);
        }
    }
}
