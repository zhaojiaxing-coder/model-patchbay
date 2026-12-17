package com.modelpatchbay.business.ticket.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.shared.AuditActor;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.UtcClock;
import com.modelpatchbay.business.ticket.contract.TicketContract.TicketDecisionRequest;
import com.modelpatchbay.business.ticket.contract.TicketContract.TicketView;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import com.modelpatchbay.business.ticket.model.TicketEntity.TicketStatus;
import com.modelpatchbay.business.ticket.model.TicketEventEntity.TicketEventType;
import com.modelpatchbay.business.ticket.model.TicketFieldNames;
import com.modelpatchbay.business.ticket.model.TicketFields;
import com.modelpatchbay.business.ticket.persistence.TicketMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class TicketServiceImpl implements TicketService {

    private final TicketDraftCreator drafts;
    private final TicketMapper ticketMapper;
    private final TicketAudit audit;
    private final TicketFieldPolicy policy;
    private final TicketFieldsCodec json;

    @Transactional
    @Override
    public TicketEntity createDraft(
            String sessionId,
            Integer sourceTurnId,
            String issueType,
            String orderId,
            TicketFields fields,
            String operation,
            String idempotencyKey,
            String requestHash) {
        return drafts.createDraft(
                sessionId,
                sourceTurnId,
                issueType,
                orderId,
                fields,
                operation,
                idempotencyKey,
                requestHash);
    }

    @Override
    public TicketEntity get(String ticketId) {
        return requireTicket(ticketMapper.selectById(ticketId));
    }

    private TicketEntity requireTicket(TicketEntity ticket) {
        if (ticket == null) {
            throw new BusinessException(
                    HttpStatus.NOT_FOUND, ErrorCode.TICKET_NOT_FOUND, "ticket not found");
        }
        return ticket;
    }

    @Override
    public List<TicketEntity> listBySession(String sessionId) {
        return ticketMapper.selectList(
                Wrappers.<TicketEntity>lambdaQuery()
                        .eq(TicketEntity::getSessionId, sessionId)
                        .orderByAsc(TicketEntity::getCreatedAt)
                        .orderByAsc(TicketEntity::getId));
    }

    @Transactional
    @Override
    public TicketEntity confirm(String ticketId, TicketDecisionRequest request) {
        return transition(ticketId, TicketStatus.CONFIRMED, request);
    }

    @Transactional
    @Override
    public TicketEntity cancel(String ticketId, TicketDecisionRequest request) {
        return transition(ticketId, TicketStatus.CANCELLED, request);
    }

    @Override
    public TicketView toView(TicketEntity ticket) {
        TicketView view = new TicketView();
        view.setId(ticket.getId());
        view.setSessionId(ticket.getSessionId());
        view.setSourceTurnId(ticket.getSourceTurnId());
        view.setStatus(ticket.getStatus());
        view.setFields(json.fromJson(ticket.getFieldsJson()));
        view.setMissingFields(List.of());
        view.setCreatedAt(ticket.getCreatedAt());
        view.setUpdatedAt(ticket.getUpdatedAt());
        return view;
    }

    private TicketEntity transition(
            String ticketId, TicketStatus target, TicketDecisionRequest request) {
        TicketEntity ticket = requireTicket(ticketMapper.findForUpdate(ticketId));
        TicketDecisionRequest decision = request == null ? new TicketDecisionRequest() : request;
        Map<String, Object> supplied =
                decision.getFields() == null ? Map.of() : decision.getFields();
        String idempotencyKey =
                decision.getIdempotencyKey() == null
                        ? ticketId + ":" + target.name()
                        : decision.getIdempotencyKey();
        if (idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new BusinessException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.INVALID_IDEMPOTENCY_KEY,
                    "invalid idempotency key");
        }
        if (audit.isReplay(ticketId, target, idempotencyKey, supplied)) {
            return ticket;
        }
        LocalDateTime now = UtcClock.now();
        var update =
                Wrappers.<TicketEntity>lambdaUpdate()
                        .eq(TicketEntity::getId, ticketId)
                        .eq(TicketEntity::getStatus, TicketStatus.DRAFT.name())
                        .set(TicketEntity::getStatus, target.name())
                        .set(TicketEntity::getUpdatedAt, now);
        Map<String, Object> fields = json.fromJson(ticket.getFieldsJson());
        if (target == TicketStatus.CONFIRMED) {
            fields = policy.merge(fields, supplied);
            update.set(TicketEntity::getFieldsJson, json.toJson(fields))
                    .set(TicketEntity::getOrderId, fields.get(TicketFieldNames.ORDER_ID))
                    .set(TicketEntity::getIssueType, fields.get(TicketFieldNames.ISSUE_TYPE));
        }
        int updated;
        try {
            updated = ticketMapper.update(null, update);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TICKET_CONFLICT, "ticket already exists");
        }
        if (updated != 1) {
            throw new BusinessException(
                    HttpStatus.CONFLICT, ErrorCode.TICKET_STATE_CONFLICT, "ticket is not in DRAFT");
        }

        audit.record(
                ticketId,
                target == TicketStatus.CONFIRMED
                        ? TicketEventType.CONFIRMED.name()
                        : TicketEventType.CANCELLED.name(),
                AuditActor.USER.value(),
                TicketStatus.DRAFT.name(),
                target.name(),
                ticket.getSourceTurnId(),
                Map.of("status", target.name(), "fields", fields, "request_fields", supplied),
                idempotencyKey);
        return get(ticketId);
    }
}
