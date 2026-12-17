package com.modelpatchbay.business.faq.model;

import com.modelpatchbay.business.intent.IntentAction;
import com.modelpatchbay.business.intent.IntentDecision;
import com.modelpatchbay.business.intent.IntentDecision.DecisionReason;

import java.util.List;

/** Only an empty retrieval triggers this policy; a nonempty result is not a confidence guarantee. */
public final class FaqEvidencePolicy {
    public static final DecisionReason NO_EVIDENCE = DecisionReason.FAQ_NO_EVIDENCE;
    public static final String CLARIFY_REPLY = "知识库中暂未找到相关资料。请补充具体产品、操作步骤或订单问题；也可以选择转人工。";
    public static final String HANDOFF_REPLY = "补充后仍未找到相关资料，已为你转接人工客服，请等待人工跟进。";

    private FaqEvidencePolicy() {}

    public static IntentDecision decide(
            IntentDecision original, FaqEvidence evidence, boolean previousMiss) {
        if (original.getAction() != IntentAction.ANSWER || !evidence.getSources().isEmpty())
            return original;
        return new IntentDecision(
                previousMiss ? IntentAction.HANDOFF : IntentAction.CLARIFY,
                original.getTask(),
                original.getIssueType(),
                List.of(),
                NO_EVIDENCE);
    }
}
