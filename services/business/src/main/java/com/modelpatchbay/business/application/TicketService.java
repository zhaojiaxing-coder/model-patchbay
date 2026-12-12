package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.ticket.*;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.common.Actor;
import com.modelpatchbay.business.common.BusinessException;
import com.modelpatchbay.business.common.IdempotencySuffix;
import com.modelpatchbay.business.common.Ids;
import com.modelpatchbay.business.common.Time;
import com.modelpatchbay.business.api.ticket.TicketDecisionRequest;
import com.modelpatchbay.business.api.ticket.TicketView;
import com.modelpatchbay.business.infrastructure.ticket.mapper.TicketEventMapper;
import com.modelpatchbay.business.infrastructure.ticket.mapper.TicketMapper;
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
            TicketEntity concurrent = ticketMapper.selectOne(
                    Wrappers.<TicketEntity>lambdaQuery()
                            .eq(TicketEntity::getSessionId, sessionId)
                            .eq(TicketEntity::getOperation, operation)
                            .eq(TicketEntity::getIdempotencyKey, idempotencyKey)
            );
            if (concurrent != null) {
                return verifySameRequest(concurrent, requestHash);
            }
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
        TicketEntity ticket = get(ticketId);
        String idempotencyKey = request != null && request.getIdempotencyKey() != null
                ? request.getIdempotencyKey()
                : ticketId + ":" + target.name();
        TicketEventEntity existingEvent = ticketEventMapper.selectOne(
                Wrappers.<TicketEventEntity>lambdaQuery()
                        .eq(TicketEventEntity::getTicketId, ticketId)
                        .eq(TicketEventEntity::getIdempotencyKey, idempotencyKey)
        );
        if (existingEvent != null) {
            if (target.name().equals(existingEvent.getToStatus())) {
                return ticket;
            }
            throw new BusinessException(
                    HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "idempotency key reused"
            );
        }

        LocalDateTime now = Time.now();
        var update = Wrappers.<TicketEntity>lambdaUpdate()
                .eq(TicketEntity::getId, ticketId)
                .eq(TicketEntity::getStatus, TicketStatus.DRAFT.name())
                .set(TicketEntity::getStatus, target.name())
                .set(TicketEntity::getUpdatedAt, now);
        if (request != null && request.getFields() != null) {
            update.set(TicketEntity::getFieldsJson, toJson(request.getFields()));
        }
        int updated = ticketMapper.update(null, update);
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
                request != null && request.getFields() != null
                        ? Map.of("status", target.name(), "fields", request.getFields())
                        : Map.of("status", target.name()),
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
