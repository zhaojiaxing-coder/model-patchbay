package com.modelpatchbay.business.conversation.application;

import com.modelpatchbay.business.conversation.contract.SendMessageRequest;
import com.modelpatchbay.business.conversation.contract.SendMessageResponse;
import com.modelpatchbay.business.conversation.model.TurnEntity;
import com.modelpatchbay.business.faq.FaqService;
import com.modelpatchbay.business.faq.model.FaqEvidence;
import com.modelpatchbay.business.faq.model.FaqEvidencePolicy;
import com.modelpatchbay.business.intent.Action;
import com.modelpatchbay.business.intent.IntentDecision;
import com.modelpatchbay.business.intent.IntentPolicy;
import com.modelpatchbay.business.intent.RequiredField;
import com.modelpatchbay.business.ticket.model.TicketExtractor;
import org.springframework.stereotype.Service;

/** Shared business decisions. Retrieval and gateway calls stay outside the turn transactions. */
@Service
public class TurnWorkflow {
    private final TurnService turns;
    private final IntentPolicy intents;
    private final TicketExtractor tickets;
    private final FaqService faq;

    public TurnWorkflow(TurnService turns, IntentPolicy intents, TicketExtractor tickets, FaqService faq) {
        this.turns = turns;
        this.intents = intents;
        this.tickets = tickets;
        this.faq = faq;
    }

    TurnClaim claim(String sessionId, SendMessageRequest request) {
        Integer turnId = request.getTurnId();
        String key = request.getIdempotencyKey() == null
                ? sessionId + ":" + turnId : request.getIdempotencyKey();
        return turns.claim(sessionId, turnId, key, request.getContent());
    }

    sealed interface Plan permits Local, Answer { }
    record Local(TurnEntity turn, TurnPersistCommand command) implements Plan { }
    record Answer(TurnEntity turn, IntentDecision decision, FaqEvidence evidence) implements Plan { }

    static final class RetrievalFailed extends RuntimeException {
        RetrievalFailed(RuntimeException cause) {
            super("FAQ retrieval failed", cause);
        }
    }

    Plan plan(TurnClaim claim, String content) {
        TurnEntity turn = claim.getTurn();
        IntentDecision decision = intents.decide(content);
        if (decision.getAction() == Action.ANSWER) {
            FaqEvidence evidence;
            try {
                evidence = faq.retrieve(content);
                decision = FaqEvidencePolicy.decide(decision, evidence, claim.isPreviousFaqMiss());
            } catch (RuntimeException exception) {
                throw new RetrievalFailed(exception);
            }
            if (decision.getAction() == Action.ANSWER) {
                return new Answer(turn, decision, evidence);
            }
        }

        TurnPersistCommand command = command(turn, decision);
        switch (decision.getAction()) {
            case CLARIFY -> command.setReply(clarifyText(decision));
            case DRAFT_TICKET -> {
                var extraction = tickets.extract(content, decision.getIssueType(), decision.getRequiredFields());
                if (extraction.isComplete()) {
                    command.setTicketFields(extraction.getFields());
                    command.setReply("已为你创建草稿工单，请确认。");
                } else {
                    command.setAction(Action.CLARIFY);
                    command.setReply(clarifyText(decision));
                }
            }
            case HANDOFF -> {
                command.setHandoffReason(decision.getReason());
                command.setReply(FaqEvidencePolicy.NO_EVIDENCE.equals(decision.getReason())
                        ? FaqEvidencePolicy.HANDOFF_REPLY : "已为你转接人工客服，请稍候。");
            }
            case REFUSE -> command.setReply("这个问题超出当前服务范围。");
            default -> throw new IllegalStateException("unhandled local action: " + decision.getAction());
        }
        return new Local(turn, command);
    }

    SendMessageResponse completeAnswer(Answer answer, String reply, String gatewayRequestId) {
        TurnPersistCommand command = command(answer.turn(), answer.decision());
        command.setReply(reply);
        command.setSources(answer.evidence().sources());
        command.setGatewayRequestId(gatewayRequestId);
        return complete(answer.turn(), command);
    }

    SendMessageResponse completeLocal(Local local) {
        return complete(local.turn(), local.command());
    }

    private SendMessageResponse complete(TurnEntity turn, TurnPersistCommand command) {
        return turns.complete(command, turn.getRequestHash(), turn.getClaimToken());
    }

    private TurnPersistCommand command(TurnEntity turn, IntentDecision decision) {
        TurnPersistCommand command = new TurnPersistCommand();
        command.setSessionId(turn.getSessionId());
        command.setTurnId(turn.getTurnId());
        command.setIdempotencyKey(turn.getIdempotencyKey());
        command.setBusinessTraceId(turn.getBusinessTraceId());
        command.setIssueType(decision.getIssueType());
        command.setDecisionReason(decision.getReason());
        command.setAction(decision.getAction());
        return command;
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
