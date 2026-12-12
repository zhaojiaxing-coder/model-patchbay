package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.faq.FaqSource;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.api.session.CreateSessionResponse;
import com.modelpatchbay.business.api.session.SessionView;
import com.modelpatchbay.business.api.session.MessageView;
import com.modelpatchbay.business.common.*;
import com.modelpatchbay.business.domain.session.*;
import com.modelpatchbay.business.domain.ticket.TicketEntity;
import com.modelpatchbay.business.domain.handoff.HandoffEntity;
import com.modelpatchbay.business.infrastructure.session.mapper.SessionMapper;
import com.modelpatchbay.business.infrastructure.session.mapper.MessageMapper;
import com.modelpatchbay.business.infrastructure.session.mapper.TurnMapper;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SessionQueryService {
    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TicketService ticketService;
    private final HandoffService handoffService;
    private final TurnMapper turnMapper;
    private final TurnService turnService;

    public SessionQueryService(SessionMapper sessionMapper, MessageMapper messageMapper,
            TicketService ticketService, HandoffService handoffService,
            TurnMapper turnMapper, TurnService turnService) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.ticketService = ticketService;
        this.handoffService = handoffService;
        this.turnMapper = turnMapper;
        this.turnService = turnService;
    }

    public CreateSessionResponse createSession() {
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

    public com.modelpatchbay.business.api.session.TurnView getTurn(String sessionId, Integer turnId) {
        requireSession(sessionId);
        var turn = turnMapper.find(sessionId, turnId);
        if (turn == null) return new com.modelpatchbay.business.api.session.TurnView("NOT_FOUND", null, null);
        return new com.modelpatchbay.business.api.session.TurnView(turn.getStatus(),
                TurnStatus.COMPLETED.name().equals(turn.getStatus()) ? turnService.replay(turn) : null,
                TurnStatus.FAILED.name().equals(turn.getStatus())
                        && com.modelpatchbay.business.infrastructure.gateway.GatewayException.PAYMENT_CARD.equals(turn.getFailureCode())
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
