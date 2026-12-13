package com.modelpatchbay.business.conversation.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.conversation.contract.CreateSessionRequest;
import com.modelpatchbay.business.conversation.contract.CreateSessionResponse;
import com.modelpatchbay.business.conversation.contract.MessageView;
import com.modelpatchbay.business.conversation.contract.SessionView;
import com.modelpatchbay.business.conversation.contract.TurnView;
import com.modelpatchbay.business.conversation.model.MessageEntity;
import com.modelpatchbay.business.conversation.model.MessageRole;
import com.modelpatchbay.business.conversation.model.SessionEntity;
import com.modelpatchbay.business.conversation.model.SessionStatus;
import com.modelpatchbay.business.conversation.model.TurnStatus;
import com.modelpatchbay.business.conversation.model.Values;
import com.modelpatchbay.business.conversation.persistence.MessageMapper;
import com.modelpatchbay.business.conversation.persistence.SessionMapper;
import com.modelpatchbay.business.conversation.persistence.TurnMapper;
import com.modelpatchbay.business.faq.model.FaqSource;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.handoff.HandoffService;
import com.modelpatchbay.business.handoff.model.HandoffEntity;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.Ids;
import com.modelpatchbay.business.shared.Time;
import com.modelpatchbay.business.ticket.application.TicketService;
import com.modelpatchbay.business.ticket.model.TicketEntity;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionService {
    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TicketService ticketService;
    private final HandoffService handoffService;
    private final TurnMapper turnMapper;
    private final TurnService turnService;

    public SessionService(SessionMapper sessionMapper, MessageMapper messageMapper,
            TicketService ticketService, HandoffService handoffService,
            TurnMapper turnMapper, TurnService turnService) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.ticketService = ticketService;
        this.handoffService = handoffService;
        this.turnMapper = turnMapper;
        this.turnService = turnService;
    }

    @Transactional
    public CreateSessionResponse createSession(CreateSessionRequest request) {
        if (request != null && (request.idempotencyKey() != null || request.inputHash() != null)) {
            String key = request.idempotencyKey();
            String hash = request.inputHash();
            if (key == null || hash == null || !key.matches("[0-9a-f]{64}") || !hash.matches("[0-9a-f]{64}")) {
                throw new BusinessException(HttpStatus.BAD_REQUEST, "INVALID_SESSION_IDENTITY",
                        "idempotencyKey and inputHash must both be SHA-256 hex digests");
            }
            sessionMapper.insertOnce(Ids.newId(), key, hash);
            SessionEntity existing = sessionMapper.findCreation(key, hash);
            if (existing == null) {
                throw new BusinessException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                        "session creation input changed");
            }
            return new CreateSessionResponse(existing.getId(), existing.getStatus());
        }

        SessionEntity session = new SessionEntity();
        session.setId(Ids.newId());
        session.setStatus(SessionStatus.ACTIVE.name());
        session.setCurrentTurnId(0);
        session.setRiskStreak(0);
        session.setVersion(0L);
        session.setCreatedAt(Time.now());
        session.setUpdatedAt(Time.now());
        sessionMapper.insert(session);
        return new CreateSessionResponse(session.getId(), session.getStatus());
    }

    public SessionView getSession(String sessionId) {
        SessionEntity session = requireSession(sessionId);
        List<MessageEntity> messages = messageMapper.selectList(
                Wrappers.<MessageEntity>lambdaQuery()
                        .eq(MessageEntity::getSessionId, sessionId)
                        .orderByAsc(MessageEntity::getTurnId)
                        .orderByAsc(MessageEntity::getId)
        );
        List<TicketEntity> tickets = ticketService.listBySession(sessionId);
        HandoffEntity handoff = handoffService.latestForSession(sessionId);

        SessionView view = new SessionView();
        view.setSessionId(sessionId);
        view.setStatus(session.getStatus());
        var sources = new java.util.HashMap<Integer, List<FaqSource>>();
        for (var turn : turnMapper.completedForSession(sessionId)) {
            sources.put(turn.getTurnId(), turnService.replay(turn).getSources());
        }
        view.setMessages(messages.stream().map(message -> {
            var item = toMessageView(message);
            if (MessageRole.ASSISTANT.value().equals(message.getRole())) {
                item.setSources(sources.getOrDefault(message.getTurnId(), List.of()));
            }
            return item;
        }).toList());
        view.setTicketCount(tickets.size());
        view.setTicketId(tickets.isEmpty() ? null : tickets.get(tickets.size() - 1).getId());
        view.setTicketFields(tickets.isEmpty()
                ? Map.of()
                : ticketService.toView(tickets.get(tickets.size() - 1)).getFields());
        view.setHandoffState(handoff == null ? Values.NONE : handoff.getState());
        return view;
    }

    public TurnView getTurn(String sessionId, Integer turnId) {
        requireSession(sessionId);
        var turn = turnMapper.find(sessionId, turnId);
        if (turn == null) return new TurnView("NOT_FOUND", null, null);
        return new TurnView(turn.getStatus(),
                TurnStatus.COMPLETED.name().equals(turn.getStatus()) ? turnService.replay(turn) : null,
                TurnStatus.FAILED.name().equals(turn.getStatus())
                        && GatewayException.PAYMENT_CARD.equals(turn.getFailureCode())
                        ? turn.getFailureCode() : null);
    }

    private SessionEntity requireSession(String sessionId) {
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null) {
            throw new BusinessException(
                    HttpStatus.NOT_FOUND, ErrorCode.SESSION_NOT_FOUND.value(), "session not found"
            );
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
