package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.session.*;
import com.modelpatchbay.business.domain.ticket.*;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.modelpatchbay.business.common.BusinessException;
import com.modelpatchbay.business.common.FieldNames;
import com.modelpatchbay.business.common.ErrorCode;
import com.modelpatchbay.business.common.GatewayMetadataKeys;
import com.modelpatchbay.business.common.GatewayScopes;
import com.modelpatchbay.business.common.RequiredField;
import com.modelpatchbay.business.common.Ids;
import com.modelpatchbay.business.common.MetadataKeys;
import com.modelpatchbay.business.common.RequestHash;
import com.modelpatchbay.business.common.Time;
import com.modelpatchbay.business.common.Values;
import com.modelpatchbay.business.application.FaqService;
import com.modelpatchbay.business.infrastructure.gateway.GatewayClient;
import com.modelpatchbay.business.infrastructure.gateway.GatewayException;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatRequest;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatResponse;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayMessage;
import com.modelpatchbay.business.domain.handoff.HandoffEntity;
import com.modelpatchbay.business.application.HandoffService;
import com.modelpatchbay.business.api.handoff.HandoffRequest;
import com.modelpatchbay.business.api.handoff.HandoffResponse;
import com.modelpatchbay.business.domain.intent.Action;
import com.modelpatchbay.business.domain.intent.IntentDecision;
import com.modelpatchbay.business.application.IntentPolicy;
import com.modelpatchbay.business.domain.intent.IssueType;
import com.modelpatchbay.business.api.session.CreateSessionResponse;
import com.modelpatchbay.business.api.session.MessageView;
import com.modelpatchbay.business.api.session.SendMessageRequest;
import com.modelpatchbay.business.api.session.SendMessageResponse;
import com.modelpatchbay.business.api.session.SessionView;
import com.modelpatchbay.business.infrastructure.session.mapper.MessageMapper;
import com.modelpatchbay.business.infrastructure.session.mapper.SessionMapper;
import com.modelpatchbay.business.domain.ticket.TicketEntity;
import com.modelpatchbay.business.domain.ticket.TicketExtraction;
import com.modelpatchbay.business.application.TicketExtractor;
import com.modelpatchbay.business.application.TicketService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class ChatTurnService {

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final TurnService turnService;
    private final TicketService ticketService;
    private final HandoffService handoffService;
    private final IntentPolicy intentPolicy;
    private final TicketExtractor ticketExtractor;
    private final FaqService faqService;
    private final GatewayClient gatewayClient;
    private final GatewayChatService gatewayChatService;

    public ChatTurnService(
            SessionMapper sessionMapper,
            MessageMapper messageMapper,
            TurnService turnService,
            TicketService ticketService,
            HandoffService handoffService,
            IntentPolicy intentPolicy,
            TicketExtractor ticketExtractor,
            FaqService faqService,
            GatewayClient gatewayClient
    ) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.turnService = turnService;
        this.ticketService = ticketService;
        this.handoffService = handoffService;
        this.intentPolicy = intentPolicy;
        this.ticketExtractor = ticketExtractor;
        this.faqService = faqService;
        this.gatewayClient = gatewayClient;
        this.gatewayChatService = new GatewayChatService(messageMapper, faqService, gatewayClient);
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

    public SendMessageResponse sendMessage(String sessionId, SendMessageRequest request) {
        String idempotencyKey = request.getIdempotencyKey() == null
                ? sessionId + ":" + request.getTurnId()
                : request.getIdempotencyKey();
        String requestHash = RequestHash.sha256(
                request.getTurnId() + ":" + request.getContent()
        );
        TurnClaim claim = turnService.claim(
                sessionId,
                request.getTurnId(),
                idempotencyKey,
                requestHash,
                request.getContent()
        );
        if (claim.isReplay()) {
            return turnService.replay(claim.getTurn());
        }

        idempotencyKey = claim.getTurn().getIdempotencyKey();
        IntentDecision decision = intentPolicy.decide(request.getContent());
        String businessTraceId = claim.getTurn().getBusinessTraceId();
        String gatewayRequestId = null;
        String reply;
        boolean createTicket = false;
        boolean handoff = false;
        Action effectiveAction = decision.getAction();
        TicketExtraction extraction = null;

        try {
            switch (decision.getAction()) {
                case ANSWER -> {
                    GatewayChatResponse gatewayResponse = callGateway(
                            sessionId, request, decision, idempotencyKey
                    );
                    gatewayRequestId = gatewayResponse.getMetadata() == null
                            ? null
                            : gatewayResponse.getMetadata().getRequestId();
                    reply = gatewayResponse.firstContent();
                    if (reply == null || reply.isBlank()) {
                        reply = "暂时无法回答，请稍后再试。";
                    }
                }
                case CLARIFY -> reply = clarifyText(decision);
                case DRAFT_TICKET -> {
                    extraction = ticketExtractor.extract(
                            request.getContent(),
                            decision.getIssueType(),
                            decision.getRequiredFields()
                    );
                    if (!extraction.isComplete()) {
                        effectiveAction = Action.CLARIFY;
                        reply = clarifyText(decision);
                    } else {
                        createTicket = true;
                        reply = "已为你创建草稿工单，请确认。";
                    }
                }
                case HANDOFF -> {
                    handoff = true;
                    reply = "已为你转接人工客服，请稍候。";
                }
                case REFUSE -> reply = "这个问题超出当前服务范围。";
                default -> throw new IllegalStateException(
                        "unhandled action: " + decision.getAction()
                );
            }

            TurnPersistCommand command = new TurnPersistCommand();
            command.setSessionId(sessionId);
            command.setTurnId(request.getTurnId());
            command.setUserContent(request.getContent());
            command.setAction(effectiveAction.name());
            command.setIssueType(decision.getIssueType());
            command.setReply(reply);
            command.setGatewayRequestId(gatewayRequestId);
            command.setBusinessTraceId(businessTraceId);
            command.setIdempotencyKey(idempotencyKey);
            command.setCreateTicket(createTicket);
            command.setTicketFields(extraction == null ? null : extraction.getFields());
            command.setHandoff(handoff);
            command.setHandoffReason(decision.getReason());
            TurnPersistResult result = turnService.complete(
                    command, requestHash, claim.getTurn().getClaimToken()
            );
            return toResponse(
                    sessionId,
                    request.getTurnId(),
                    effectiveAction,
                    reply,
                    result,
                    businessTraceId,
                    gatewayRequestId
            );
        } catch (RuntimeException exception) {
            if (exception instanceof GatewayException gateway && gateway.isPaymentCard()) {
                turnService.failPaymentCard(claim.getTurn(), gateway.getRequestId());
            } else {
                turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
            }
            throw exception;
        }
    }

    public HandoffResponse requestHandoff(String sessionId, HandoffRequest request) {
        String idempotencyKey = request.getIdempotencyKey() == null
                ? sessionId + ":" + request.getTurnId() + ":handoff"
                : request.getIdempotencyKey();
        String requestHash = RequestHash.sha256(
                request.getTurnId() + ":handoff:" + request.getReason()
        );
        TurnClaim claim = turnService.claimHandoff(
                sessionId, request.getTurnId(), idempotencyKey, requestHash
        );
        if (claim.isReplay()) {
            return toHandoffResponse(sessionId, turnService.replay(claim.getTurn()));
        }

        String businessTraceId = claim.getTurn().getBusinessTraceId();
        try {
            TurnPersistCommand command = new TurnPersistCommand();
            command.setSessionId(sessionId);
            command.setTurnId(request.getTurnId());
            command.setUserContent(Values.HANDOFF_MESSAGE);
            command.setAction(Action.HANDOFF.name());
            command.setIssueType(IssueType.HANDOFF.value());
            command.setReply("已为你转接人工客服，请稍候。");
            command.setBusinessTraceId(businessTraceId);
            command.setIdempotencyKey(idempotencyKey);
            command.setHandoff(true);
            command.setHandoffReason(request.getReason());
            TurnPersistResult result = turnService.complete(
                    command, requestHash, claim.getTurn().getClaimToken()
            );
            HandoffResponse response = new HandoffResponse();
            response.setSessionId(sessionId);
            response.setHandoffState(result.getHandoffState());
            response.setTicketCount(ticketService.listBySession(sessionId).size());
            return response;
        } catch (RuntimeException exception) {
            turnService.fail(
                    sessionId, request.getTurnId(), claim.getTurn().getClaimToken()
            );
            throw exception;
        }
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
        view.setMessages(messages.stream().map(this::toMessageView).toList());
        view.setTicketCount(tickets.size());
        view.setTicketId(tickets.isEmpty() ? null : tickets.get(tickets.size() - 1).getId());
        view.setTicketFields(tickets.isEmpty()
                ? Map.of()
                : ticketService.toView(tickets.get(tickets.size() - 1)).getFields());
        view.setHandoffState(handoff == null ? Values.NONE : handoff.getState());
        return view;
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

    private GatewayChatResponse callGateway(
            String sessionId,
            SendMessageRequest request,
            IntentDecision decision,
            String idempotencyKey
    ) {
        return gatewayChatService.chat(sessionId, request, decision, idempotencyKey);
        /*
        GatewayChatRequest gatewayRequest = new GatewayChatRequest();
        gatewayRequest.setStream(false);
        List<GatewayMessage> messages = new ArrayList<>();
        String faqContext = faqService.context(request.getContent());
        if (!faqContext.isBlank()) {
            messages.add(new GatewayMessage(MessageRole.SYSTEM.value(), faqContext));
        }
        messages.addAll(history(sessionId));
        gatewayRequest.setMessages(messages);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.TASK, decision.getTask());
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SCOPE, GatewayScopes.BUSINESS);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.SESSION_ID, sessionId);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.TURN_ID, request.getTurnId());
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.IDEMPOTENCY_KEY, idempotencyKey);
        gatewayRequest.getMetadata().put(GatewayMetadataKeys.MAX_OUTPUT_TOKENS, 256);
        return gatewayClient.chat(gatewayRequest);
        */
    }

    private List<GatewayMessage> history(String sessionId) {
        List<MessageEntity> messages = messageMapper.selectList(
                Wrappers.<MessageEntity>lambdaQuery()
                        .eq(MessageEntity::getSessionId, sessionId)
                        .orderByAsc(MessageEntity::getTurnId)
                        .orderByAsc(MessageEntity::getId)
        );
        List<GatewayMessage> history = new ArrayList<>();
        for (MessageEntity message : messages) {
            history.add(new GatewayMessage(message.getRole(), message.getContent()));
        }
        return history;
    }

    private SendMessageResponse toResponse(
            String sessionId,
            Integer turnId,
            Action action,
            String reply,
            TurnPersistResult result,
            String businessTraceId,
            String gatewayRequestId
    ) {
        SendMessageResponse response = new SendMessageResponse();
        response.setSessionId(sessionId);
        response.setTurnId(turnId);
        response.setAction(action.name());
        response.setReply(reply);
        response.setSessionStatus(result.getSessionStatus());
        response.setTicketCount(result.getTicketCount());
        response.setTicketId(result.getTicketId());
        response.setTicketFields(result.getTicketFields());
        response.setHandoffState(result.getHandoffState());
        response.setBusinessTraceId(businessTraceId);
        response.setGatewayRequestId(gatewayRequestId);
        return response;
    }

    private HandoffResponse toHandoffResponse(String sessionId, SendMessageResponse replay) {
        HandoffResponse response = new HandoffResponse();
        response.setSessionId(sessionId);
        response.setHandoffState(replay.getHandoffState());
        response.setTicketCount(replay.getTicketCount());
        return response;
    }

    private String clarifyText(IntentDecision decision) {
        if (decision.getRequiredFields().contains(RequiredField.ORDER_ID.value())) {
            return "请提供订单号，我帮你处理。";
        }
        if (decision.getRequiredFields().contains(RequiredField.SUMMARY.value())) {
            return "请补充具体问题和错误信息。";
        }
        return "请补充更多信息。";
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
