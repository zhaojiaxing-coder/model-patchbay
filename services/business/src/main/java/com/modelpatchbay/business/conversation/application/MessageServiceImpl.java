package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.application.TurnTransactionService.CompleteTurnCommand;
import com.modelpatchbay.business.conversation.application.TurnTransactionService.TurnClaimResult;
import com.modelpatchbay.business.conversation.contract.MessageContract.HandoffRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.HandoffResponse;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.gateway.GatewayClient;
import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.intent.IntentDecision.IssueType;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class MessageServiceImpl implements MessageService {
    private final TurnTransactionService turnService;
    private final MessageWorkflow workflow;
    private final GatewayRequestFactory requests;
    private final GatewayClient gateway;

    @Override
    public SendMessageResponse sendMessage(String sessionId, SendMessageRequest request) {
        var claim = workflow.start(sessionId, request);
        var turn = claim.getTurn();
        if (claim.isReplay()) {
            return turnService.replay(turn);
        }

        try {
            return switch (workflow.plan(claim, request.getContent())) {
                case MessageWorkflow.LocalReply local -> workflow.completeLocal(local);
                case MessageWorkflow.GatewayAnswer answer -> answerFaq(answer);
            };
        } catch (RuntimeException exception) {
            if (exception instanceof GatewayException gatewayError
                    && gatewayError.isPaymentCard()) {
                turnService.failPaymentCard(turn, gatewayError.getRequestId());
            } else {
                turnService.fail(sessionId, request.getTurnId(), turn.getClaimToken());
            }
            throw exception;
        }
    }

    private SendMessageResponse answerFaq(MessageWorkflow.GatewayAnswer answer) {
        var response = gateway.chat(requests.chatRequest(answer));
        String requestId =
                response.getMetadata() == null ? null : response.getMetadata().getRequestId();
        String reply = response.firstContent();
        if (reply == null || reply.isBlank()) {
            reply = "暂时无法回答，请稍后再试。";
        }
        return workflow.completeAnswer(answer, reply, requestId);
    }

    @Override
    public HandoffResponse requestHandoff(String sessionId, HandoffRequest request) {
        String idempotencyKey =
                request.getIdempotencyKey() == null
                        ? sessionId + ":" + request.getTurnId() + ":handoff"
                        : request.getIdempotencyKey();
        TurnClaimResult claim =
                turnService.claimHandoff(
                        sessionId, request.getTurnId(), idempotencyKey, request.getReason());
        if (claim.isReplay()) {
            return toHandoffResponse(sessionId, turnService.replay(claim.getTurn()));
        }

        String businessTraceId = claim.getTurn().getBusinessTraceId();
        try {
            CompleteTurnCommand command = new CompleteTurnCommand();
            command.setSessionId(sessionId);
            command.setTurnId(request.getTurnId());
            command.setAction(IntentAction.HANDOFF);
            command.setIssueType(IssueType.HANDOFF.value());
            command.setReply("已为你转接人工客服，请稍候。");
            command.setBusinessTraceId(businessTraceId);
            command.setIdempotencyKey(claim.getTurn().getIdempotencyKey());
            command.setManualHandoff(true);
            command.setHandoffReason(request.getReason());
            SendMessageResponse result =
                    turnService.complete(
                            command,
                            claim.getTurn().getRequestHash(),
                            claim.getTurn().getClaimToken());
            return toHandoffResponse(sessionId, result);
        } catch (RuntimeException exception) {
            turnService.fail(sessionId, request.getTurnId(), claim.getTurn().getClaimToken());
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
