package com.modelpatchbay.business.application;

import java.util.List;
import com.modelpatchbay.business.domain.faq.FaqSource;
import com.modelpatchbay.business.domain.faq.FaqEvidence;
import com.modelpatchbay.business.domain.faq.FaqEvidencePolicy;
import com.modelpatchbay.business.domain.session.*;
import com.modelpatchbay.business.domain.ticket.*;

import com.modelpatchbay.business.common.RequiredField;
import com.modelpatchbay.business.common.RequestHash;
import com.modelpatchbay.business.common.Values;
import com.modelpatchbay.business.infrastructure.gateway.GatewayException;
import com.modelpatchbay.business.infrastructure.gateway.dto.GatewayChatResponse;
import com.modelpatchbay.business.api.handoff.HandoffRequest;
import com.modelpatchbay.business.api.handoff.HandoffResponse;
import com.modelpatchbay.business.domain.intent.Action;
import com.modelpatchbay.business.domain.intent.IntentDecision;
import com.modelpatchbay.business.domain.intent.IssueType;
import com.modelpatchbay.business.api.session.SendMessageRequest;
import com.modelpatchbay.business.api.session.SendMessageResponse;
import com.modelpatchbay.business.domain.ticket.TicketExtraction;
import org.springframework.stereotype.Service;

@Service
public class ChatTurnService {

    private final TurnService turnService;
    private final TicketService ticketService;
    private final IntentPolicy intentPolicy;
    private final TicketExtractor ticketExtractor;
    private final GatewayChatService gatewayChatService;

    public ChatTurnService(
            TurnService turnService,
            TicketService ticketService,
            IntentPolicy intentPolicy,
            TicketExtractor ticketExtractor,
            GatewayChatService gatewayChatService
    ) {
        this.turnService = turnService;
        this.ticketService = ticketService;
        this.intentPolicy = intentPolicy;
        this.ticketExtractor = ticketExtractor;
        this.gatewayChatService = gatewayChatService;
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
        List<FaqSource> sources = List.of();
        String reply;
        boolean createTicket = false;
        boolean handoff = false;
        Action effectiveAction = decision.getAction();
        TicketExtraction extraction = null;

        try {
            FaqEvidence evidence = null;
            if (decision.getAction() == Action.ANSWER) {
                evidence = gatewayChatService.evidence(request.getContent());
                decision = FaqEvidencePolicy.decide(decision, evidence, claim.isPreviousFaqMiss());
                effectiveAction = decision.getAction();
            }
            switch (decision.getAction()) {
                case ANSWER -> {
                    var answer = gatewayChatService.chat(
                            sessionId, request, decision, idempotencyKey, evidence
                    );
                    GatewayChatResponse gatewayResponse = answer.response();
                    sources = answer.evidence().sources();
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
                    reply = FaqEvidencePolicy.NO_EVIDENCE.equals(decision.getReason())
                            ? FaqEvidencePolicy.HANDOFF_REPLY : "已为你转接人工客服，请稍候。";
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
            command.setDecisionReason(decision.getReason());
            command.setIssueType(decision.getIssueType());
            command.setReply(reply);
            command.setSources(sources);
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
            var response = toResponse(
                    sessionId,
                    request.getTurnId(),
                    effectiveAction,
                    reply,
                    result,
                    businessTraceId,
                    gatewayRequestId
            );
            response.setSources(sources);
            response.setDecisionReason(decision.getReason());
            return response;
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
        if (FaqEvidencePolicy.NO_EVIDENCE.equals(decision.getReason())) return FaqEvidencePolicy.CLARIFY_REPLY;
        if (decision.getRequiredFields().contains(RequiredField.ORDER_ID.value())) {
            return "请提供订单号，我帮你处理。";
        }
        if (decision.getRequiredFields().contains(RequiredField.SUMMARY.value())) {
            return "请补充具体问题和错误信息。";
        }
        return "请补充更多信息。";
    }


}
