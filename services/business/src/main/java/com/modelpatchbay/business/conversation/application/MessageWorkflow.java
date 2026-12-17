package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.application.TurnTransactionService.CompleteTurnCommand;
import com.modelpatchbay.business.conversation.application.TurnTransactionService.TurnClaimResult;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.MessageContract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.faq.FaqService;
import com.modelpatchbay.business.faq.model.FaqEvidence;
import com.modelpatchbay.business.faq.model.FaqEvidencePolicy;
import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.intent.IntentDecision;
import com.modelpatchbay.business.intent.IntentDecision.RequiredField;
import com.modelpatchbay.business.intent.IntentPolicy;
import com.modelpatchbay.business.ticket.model.TicketExtractor;

import lombok.RequiredArgsConstructor;
import lombok.Value;

import org.springframework.stereotype.Component;

/** Shared business decisions. Retrieval and gateway calls stay outside the turn transactions. */
@Component
@RequiredArgsConstructor
public class MessageWorkflow {
    private final TurnTransactionService turns;
    private final IntentPolicy intents;
    private final TicketExtractor tickets;
    private final FaqService faq;

    TurnClaimResult start(String sessionId, SendMessageRequest request) {
        Integer turnId = request.getTurnId();
        String key =
                request.getIdempotencyKey() == null
                        ? sessionId + ":" + turnId
                        : request.getIdempotencyKey();
        return turns.claim(sessionId, turnId, key, request.getContent());
    }

    sealed interface ReplyPlan permits LocalReply, GatewayAnswer {}

    @Value
    static class LocalReply implements ReplyPlan {
        TurnEntity turn;
        CompleteTurnCommand command;
    }

    @Value
    static class GatewayAnswer implements ReplyPlan {
        TurnEntity turn;
        IntentDecision decision;
        FaqEvidence evidence;
    }

    static final class FaqRetrievalException extends RuntimeException {
        FaqRetrievalException(RuntimeException cause) {
            super("FAQ retrieval failed", cause);
        }
    }

    ReplyPlan plan(TurnClaimResult claim, String content) {
        TurnEntity turn = claim.getTurn();
        IntentDecision decision = intents.decide(content);
        if (decision.getAction() == IntentAction.ANSWER) {
            FaqEvidence evidence;
            try {
                evidence = faq.retrieve(content);
                decision = FaqEvidencePolicy.decide(decision, evidence, claim.isPreviousFaqMiss());
            } catch (RuntimeException exception) {
                throw new FaqRetrievalException(exception);
            }
            if (decision.getAction() == IntentAction.ANSWER) {
                return new GatewayAnswer(turn, decision, evidence);
            }
        }

        CompleteTurnCommand command = command(turn, decision);
        switch (decision.getAction()) {
            case CLARIFY -> command.setReply(clarifyText(decision));
            case DRAFT_TICKET -> {
                var extraction =
                        tickets.extract(
                                content,
                                decision.getIssueType().value(),
                                decision.getRequiredFields().stream()
                                        .map(RequiredField::value)
                                        .toList());
                if (extraction.isComplete()) {
                    command.setTicketFields(extraction.getFields());
                    command.setReply("已为你创建草稿工单，请确认。");
                } else {
                    command.setAction(IntentAction.CLARIFY);
                    command.setReply(clarifyText(decision));
                }
            }
            case HANDOFF -> {
                command.setHandoffReason(decision.getReason().value());
                command.setReply(
                        decision.getReason() == FaqEvidencePolicy.NO_EVIDENCE
                                ? FaqEvidencePolicy.HANDOFF_REPLY
                                : "已为你转接人工客服，请稍候。");
            }
            case REFUSE -> command.setReply("这个问题超出当前服务范围。");
            default ->
                    throw new IllegalStateException(
                            "unhandled local action: " + decision.getAction());
        }
        return new LocalReply(turn, command);
    }

    SendMessageResponse completeAnswer(
            GatewayAnswer answer, String reply, String gatewayRequestId) {
        CompleteTurnCommand command = command(answer.getTurn(), answer.getDecision());
        command.setReply(reply);
        command.setSources(answer.getEvidence().getSources());
        command.setGatewayRequestId(gatewayRequestId);
        return complete(answer.getTurn(), command);
    }

    SendMessageResponse completeLocal(LocalReply local) {
        return complete(local.getTurn(), local.getCommand());
    }

    private SendMessageResponse complete(TurnEntity turn, CompleteTurnCommand command) {
        return turns.complete(command, turn.getRequestHash(), turn.getClaimToken());
    }

    private CompleteTurnCommand command(TurnEntity turn, IntentDecision decision) {
        CompleteTurnCommand command = new CompleteTurnCommand();
        command.setSessionId(turn.getSessionId());
        command.setTurnId(turn.getTurnId());
        command.setIdempotencyKey(turn.getIdempotencyKey());
        command.setBusinessTraceId(turn.getBusinessTraceId());
        command.setIssueType(decision.getIssueType().value());
        command.setDecisionReason(decision.getReason().value());
        command.setAction(decision.getAction());
        return command;
    }

    private String clarifyText(IntentDecision decision) {
        if (decision.getReason() == FaqEvidencePolicy.NO_EVIDENCE)
            return FaqEvidencePolicy.CLARIFY_REPLY;
        if (decision.getRequiredFields().contains(RequiredField.ORDER_ID)) {
            return "请提供订单号，我帮你处理。";
        }
        if (decision.getRequiredFields().contains(RequiredField.SUMMARY)) {
            return "请补充具体问题和错误信息。";
        }
        return "请补充更多信息。";
    }
}
