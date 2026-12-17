package com.modelpatchbay.business.conversation.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.conversation.contract.SessionContract.CreateSessionRequest;
import com.modelpatchbay.business.conversation.contract.SessionContract.CreateSessionResponse;
import com.modelpatchbay.business.conversation.contract.SessionContract.MessageView;
import com.modelpatchbay.business.conversation.contract.SessionContract.SessionView;
import com.modelpatchbay.business.conversation.contract.SessionContract.TurnView;
import com.modelpatchbay.business.conversation.model.HandoffDefaults;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageEntity.MessageRole;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import com.modelpatchbay.business.conversation.model.SessionEntity.SessionStatus;
import com.modelpatchbay.business.conversation.model.TurnEntity.TurnStatus;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.conversation.persistence.SessionMapper;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.faq.model.FaqEvidence.FaqSource;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.handoff.HandoffService;
import com.modelpatchbay.business.handoff.model.HandoffEntity;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.BusinessIds;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.UtcClock;
import com.modelpatchbay.business.ticket.application.TicketService;
import com.modelpatchbay.business.ticket.model.TicketEntity;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class SessionServiceImpl implements SessionService {
    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TicketService ticketService;
    private final HandoffService handoffService;
    private final TurnMapper turnMapper;
    private final TurnTransactionService turnService;

    @Transactional
    @Override
    public CreateSessionResponse createSession(CreateSessionRequest request) {
        if (request != null
                && (request.getIdempotencyKey() != null || request.getInputHash() != null)) {
            String key = request.getIdempotencyKey();
            String hash = request.getInputHash();
            if (key == null
                    || hash == null
                    || !key.matches("[0-9a-f]{64}")
                    || !hash.matches("[0-9a-f]{64}")) {
                throw new BusinessException(
                        HttpStatus.BAD_REQUEST,
                        ErrorCode.INVALID_SESSION_IDENTITY,
                        "idempotencyKey and inputHash must both be SHA-256 hex digests");
            }
            sessionMapper.insertOnce(BusinessIds.newId(), key, hash);
            SessionEntity existing = sessionMapper.findCreation(key, hash);
            if (existing == null) {
                throw new BusinessException(
                        HttpStatus.CONFLICT,
                        ErrorCode.IDEMPOTENCY_CONFLICT,
                        "session creation input changed");
            }
            return new CreateSessionResponse(existing.getId(), existing.getStatus());
        }

        SessionEntity session = new SessionEntity();
        session.setId(BusinessIds.newId());
        session.setStatus(SessionStatus.ACTIVE.name());
        session.setCurrentTurnId(0);
        session.setRiskStreak(0);
        session.setVersion(0L);
        session.setCreatedAt(UtcClock.now());
        session.setUpdatedAt(UtcClock.now());
        sessionMapper.insert(session);
        return new CreateSessionResponse(session.getId(), session.getStatus());
    }

    @Override
    public SessionView getSession(String sessionId) {
        SessionEntity session = requireSession(sessionId);
        List<MessageEntity> messages =
                messageMapper.selectList(
                        Wrappers.<MessageEntity>lambdaQuery()
                                .eq(MessageEntity::getSessionId, sessionId)
                                .orderByAsc(MessageEntity::getTurnId)
                                .orderByAsc(MessageEntity::getId));
        List<TicketEntity> tickets = ticketService.listBySession(sessionId);
        HandoffEntity handoff = handoffService.latestForSession(sessionId);

        SessionView view = new SessionView();
        view.setSessionId(sessionId);
        view.setStatus(session.getStatus());
        var sources = new java.util.HashMap<Integer, List<FaqSource>>();
        for (var turn : turnMapper.completedForSession(sessionId)) {
            sources.put(turn.getTurnId(), turnService.replay(turn).getSources());
        }
        view.setMessages(
                messages.stream()
                        .map(
                                message -> {
                                    var item = toMessageView(message);
                                    if (MessageRole.ASSISTANT.value().equals(message.getRole())) {
                                        item.setSources(
                                                sources.getOrDefault(
                                                        message.getTurnId(), List.of()));
                                    }
                                    return item;
                                })
                        .toList());
        view.setTicketCount(tickets.size());
        if (tickets.isEmpty()) {
            view.setTicketFields(Map.of());
        } else {
            var latest = tickets.getLast();
            view.setTicketId(latest.getId());
            view.setTicketFields(ticketService.toView(latest).getFields());
        }
        view.setHandoffState(handoff == null ? HandoffDefaults.NONE : handoff.getState());
        return view;
    }

    @Override
    public TurnView getTurn(String sessionId, Integer turnId) {
        requireSession(sessionId);
        var turn = turnMapper.find(sessionId, turnId);
        if (turn == null) return new TurnView("NOT_FOUND", null, null);
        return new TurnView(
                turn.getStatus(),
                TurnStatus.COMPLETED.name().equals(turn.getStatus())
                        ? turnService.replay(turn)
                        : null,
                TurnStatus.FAILED.name().equals(turn.getStatus())
                                && GatewayException.PAYMENT_CARD.equals(turn.getFailureCode())
                        ? turn.getFailureCode()
                        : null);
    }

    private SessionEntity requireSession(String sessionId) {
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null) {
            throw new BusinessException(
                    HttpStatus.NOT_FOUND, ErrorCode.SESSION_NOT_FOUND, "session not found");
        }
        return session;
    }

    private MessageView toMessageView(MessageEntity message) {
        MessageView view = new MessageView();
        view.setTurnId(message.getTurnId());
        view.setRole(message.getRole());
        view.setContent(message.getContent());
        view.setAction(message.getAction());
        view.setGatewayRequestId(message.getGatewayRequestId());
        view.setBusinessTraceId(message.getBusinessTraceId());
        return view;
    }
}
