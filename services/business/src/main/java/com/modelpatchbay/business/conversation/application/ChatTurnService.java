package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.HandoffRequest;
import com.modelpatchbay.business.conversation.contract.HandoffResponse;
import com.modelpatchbay.business.conversation.contract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.SendMessageResponse;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.intent.Action;
import com.modelpatchbay.business.intent.IssueType;
import org.springframework.stereotype.Service;

@Service
public class ChatTurnService {
    private final TurnService turnService;
    private final TurnWorkflow workflow;
    private final GatewayChatService gateway;

    public ChatTurnService(TurnService turnService,
                           TurnWorkflow workflow, GatewayChatService gateway) {
        this.turnService = turnService;
        this.workflow = workflow;
        this.gateway = gateway;
    }

    public SendMessageResponse sendMessage(String sessionId, SendMessageRequest request) {
        TurnClaim claim = workflow.claim(sessionId, request);
        var turn = claim.getTurn();
        if (claim.isReplay()) {
            return turnService.replay(turn);
        }

        try {
            return switch (workflow.plan(claim, request.getContent())) {
                case TurnWorkflow.Local local -> workflow.completeLocal(local);
                case TurnWorkflow.Answer answer -> answerFaq(answer);
            };
        } catch (RuntimeException exception) {
            if (exception instanceof GatewayException gatewayError && gatewayError.isPaymentCard()) {
                turnService.failPaymentCard(turn, gatewayError.getRequestId());
            } else {
                turnService.fail(sessionId, request.getTurnId(), turn.getClaimToken());
            }
            throw exception;
        }
    }

    private SendMessageResponse answerFaq(TurnWorkflow.Answer answer) {
        var response = gateway.chat(answer);
        String requestId = response.getMetadata() == null ? null : response.getMetadata().getRequestId();
        String reply = response.firstContent();
        if (reply == null || reply.isBlank()) {
            reply = "暂时无法回答，请稍后再试。";
        }
        return workflow.completeAnswer(answer, reply, requestId);
    }

    public HandoffResponse requestHandoff(String sessionId, HandoffRequest request) {
        String idempotencyKey = request.getIdempotencyKey() == null
                ? sessionId + ":" + request.getTurnId() + ":handoff"
                : request.getIdempotencyKey();
        TurnClaim claim = turnService.claimHandoff(
                sessionId, request.getTurnId(), idempotencyKey, request.getReason()
        );
        if (claim.isReplay()) {
            return toHandoffResponse(sessionId, turnService.replay(claim.getTurn()));
        }

        String businessTraceId = claim.getTurn().getBusinessTraceId();
        try {
            TurnPersistCommand command = new TurnPersistCommand();
            command.setSessionId(sessionId);
            command.setTurnId(request.getTurnId());
            command.setAction(Action.HANDOFF);
            command.setIssueType(IssueType.HANDOFF.value());
            command.setReply("已为你转接人工客服，请稍候。");
            command.setBusinessTraceId(businessTraceId);
            command.setIdempotencyKey(claim.getTurn().getIdempotencyKey());
            command.setManualHandoff(true);
            command.setHandoffReason(request.getReason());
            SendMessageResponse result = turnService.complete(
                    command, claim.getTurn().getRequestHash(), claim.getTurn().getClaimToken()
            );
            return toHandoffResponse(sessionId, result);
        } catch (RuntimeException exception) {
            turnService.fail(
                    sessionId, request.getTurnId(), claim.getTurn().getClaimToken()
            );
            throw exception;
        }
    }

    private HandoffResponse toHandoffResponse(String sessionId, SendMessageResponse replay) {
        HandoffResponse response = new HandoffResponse();
        response.setSessionId(sessionId);
        response.setHandoffState(replay.getHandoffState());
        response.setTicketCount(replay.getTicketCount());
        return response;
    }
}
