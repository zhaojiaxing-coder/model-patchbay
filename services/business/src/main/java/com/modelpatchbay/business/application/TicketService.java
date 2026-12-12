package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.ticket.*;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.common.Actor;
import com.modelpatchbay.business.common.BusinessException;
import com.modelpatchbay.business.common.IdempotencySuffix;
import com.modelpatchbay.business.common.Ids;
import com.modelpatchbay.business.common.Time;
import com.modelpatchbay.business.common.FieldNames;
import com.modelpatchbay.business.domain.intent.IssueType;
import com.modelpatchbay.business.api.ticket.TicketDecisionRequest;
import com.modelpatchbay.business.api.ticket.TicketView;
import com.modelpatchbay.business.infrastructure.ticket.mapper.TicketEventMapper;
import com.modelpatchbay.business.infrastructure.ticket.mapper.TicketMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.LinkedHashMap;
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
    private final TicketEventMapper ticketEventMapper;
    private final ObjectMapper objectMapper;

    public TicketService(
            TicketMapper ticketMapper,
            TicketEventMapper ticketEventMapper,
            ObjectMapper objectMapper
    ) {
        this.ticketMapper = ticketMapper;
        this.ticketEventMapper = ticketEventMapper;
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
        insertEvent(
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
        TicketEventEntity existingEvent = ticketEventMapper.selectOne(
                Wrappers.<TicketEventEntity>lambdaQuery()
                        .eq(TicketEventEntity::getTicketId, ticketId)
                        .eq(TicketEventEntity::getIdempotencyKey, idempotencyKey)
        );
        if (existingEvent != null) {
            Map<String, Object> previous = fromJson(existingEvent.getPayloadJson());
            Object previousRequest = previous.get("request_fields");
            // Older events recorded the supplied fields directly, before merged-field auditing.
            if (!previous.containsKey("request_fields")) {
                previousRequest = previous.getOrDefault("fields", Map.of());
            }
            if (target.name().equals(existingEvent.getToStatus()) && supplied.equals(previousRequest)) {
                return ticket;
            }
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "idempotency key reused"
            );
        }

        if (target == TicketStatus.CONFIRMED) {
            validateFields(supplied);
        }
        LocalDateTime now = Time.now();
        var update = Wrappers.<TicketEntity>lambdaUpdate()
                .eq(TicketEntity::getId, ticketId)
                .eq(TicketEntity::getStatus, TicketStatus.DRAFT.name())
                .set(TicketEntity::getStatus, target.name())
                .set(TicketEntity::getUpdatedAt, now);
        Map<String, Object> fields = new LinkedHashMap<>(fromJson(ticket.getFieldsJson()));
        if (target == TicketStatus.CONFIRMED) {
            fields.putAll(supplied);
            String issue = fields.get(FieldNames.ISSUE_TYPE) instanceof String value ? value : "";
            String summary = fields.get(FieldNames.SUMMARY) instanceof String value ? value : "";
            String order = fields.get(FieldNames.ORDER_ID) instanceof String value ? value : "";
            if (summary.isBlank() || issue.isBlank()
                    || ((IssueType.REFUND.value().equals(issue) || IssueType.INVOICE.value().equals(issue))
                        && order.isBlank())) {
                throw invalidFields();
            }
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

        insertEvent(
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

    private void validateFields(Map<String, Object> fields) {
        Map<String, Integer> limits = Map.of(
                FieldNames.ORDER_ID, 64, FieldNames.ISSUE_TYPE, 32,
                FieldNames.PRIORITY, 6, FieldNames.CONTACT, 255, FieldNames.SUMMARY, 200);
        for (var entry : fields.entrySet()) {
            Integer limit = limits.get(entry.getKey());
            if (limit == null || !(entry.getValue() instanceof String value)
                    || value.length() > limit || value.indexOf('\0') >= 0) {
                throw invalidFields();
            }
            if (!FieldNames.CONTACT.equals(entry.getKey()) && value.isBlank()) {
                throw invalidFields();
            }
        }
        Object priority = fields.get(FieldNames.PRIORITY);
        if (priority != null && !List.of(TicketPriority.HIGH.value(), TicketPriority.NORMAL.value()).contains(priority)) {
            throw invalidFields();
        }
        Object issue = fields.get(FieldNames.ISSUE_TYPE);
        if (issue != null && java.util.Arrays.stream(IssueType.values()).noneMatch(value -> value.value().equals(issue))) {
            throw invalidFields();
        }
    }

    private BusinessException invalidFields() {
        return new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_TICKET_FIELDS", "invalid ticket fields");
    }

    private TicketEntity verifySameRequest(TicketEntity ticket, String requestHash) {
        if (!ticket.getRequestHash().equals(requestHash)) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "request hash mismatch"
            );
        }
        return ticket;
    }

    private void insertEvent(
            String ticketId,
            String eventType,
            String actor,
            String fromStatus,
            String toStatus,
            Integer sourceTurnId,
            Map<String, Object> payload,
            String idempotencyKey
    ) {
        TicketEventEntity event = new TicketEventEntity();
        event.setId(Ids.newId());
        event.setTicketId(ticketId);
        event.setEventType(eventType);
        event.setActor(actor);
        event.setFromStatus(fromStatus);
        event.setToStatus(toStatus);
        event.setSourceTurnId(sourceTurnId);
        event.setPayloadJson(toJson(payload));
        event.setIdempotencyKey(idempotencyKey);
        event.setCreatedAt(Time.now());
        ticketEventMapper.insert(event);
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
