package com.modelpatchbay.business.ticket.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.BusinessIds;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.UtcClock;
import com.modelpatchbay.business.ticket.model.TicketEntity.TicketStatus;
import com.modelpatchbay.business.ticket.model.TicketEventEntity;
import com.modelpatchbay.business.ticket.persistence.TicketEventMapper;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

@Component
final class TicketAudit {
    private final TicketEventMapper ticketEventMapper;
    private final ObjectMapper objectMapper;

    TicketAudit(TicketEventMapper ticketEventMapper, ObjectMapper objectMapper) {
        this.ticketEventMapper = ticketEventMapper;
        this.objectMapper = objectMapper;
    }

    boolean isReplay(
            String ticketId,
            TicketStatus target,
            String idempotencyKey,
            Map<String, Object> supplied) {
        TicketEventEntity existingEvent =
                ticketEventMapper.selectOne(
                        Wrappers.<TicketEventEntity>lambdaQuery()
                                .eq(TicketEventEntity::getTicketId, ticketId)
                                .eq(TicketEventEntity::getIdempotencyKey, idempotencyKey));
        if (existingEvent != null) {
            Map<String, Object> previous = payload(existingEvent.getPayloadJson());
            Object previousRequest = previous.get("request_fields");
            // Older events recorded the supplied fields directly, before merged-field auditing.
            if (!previous.containsKey("request_fields")) {
                previousRequest = previous.getOrDefault("fields", Map.of());
            }
            if (target.name().equals(existingEvent.getToStatus())
                    && supplied.equals(previousRequest)) {
                return true;
            }
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.IDEMPOTENCY_CONFLICT, "idempotency key reused");
        }

        return false;
    }

    void record(
            String ticketId,
            String eventType,
            String actor,
            String fromStatus,
            String toStatus,
            Integer sourceTurnId,
            Map<String, Object> payload,
            String idempotencyKey) {
        TicketEventEntity event = new TicketEventEntity();
        event.setId(BusinessIds.newId());
        event.setTicketId(ticketId);
        event.setEventType(eventType);
        event.setActor(actor);
        event.setFromStatus(fromStatus);
        event.setToStatus(toStatus);
        event.setSourceTurnId(sourceTurnId);
        try {
            event.setPayloadJson(objectMapper.writeValueAsString(payload));
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot serialize ticket event", exception);
        }
        event.setIdempotencyKey(idempotencyKey);
        event.setCreatedAt(UtcClock.now());
        ticketEventMapper.insert(event);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> payload(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (JacksonException exception) {
            throw new IllegalStateException("cannot parse ticket event", exception);
        }
    }
}
