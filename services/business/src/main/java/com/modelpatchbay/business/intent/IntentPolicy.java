package com.modelpatchbay.business.intent;

import com.modelpatchbay.business.intent.IntentDecision.DecisionReason;
import com.modelpatchbay.business.intent.IntentDecision.IssueType;
import com.modelpatchbay.business.intent.IntentDecision.RequiredField;
import com.modelpatchbay.business.intent.IntentDecision.TaskType;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

@Component
public class IntentPolicy {

    private static final Pattern ORDER_ID = Pattern.compile("\\b[A-Z]{1,4}-?\\d{6,}\\b");

    private static final List<String> HANDOFF = List.of("转人工", "人工客服", "找人工", "投诉", "经理", "消协");
    private static final List<String> OUT_OF_SCOPE =
            List.of("写诗", "写一首诗", "天气", "讲笑话", "翻译", "写代码");
    private static final List<String> UNRESOLVED = List.of("没解决", "还是不行", "问了三次", "反复", "一直没");
    private static final List<String> BUG = List.of("闪退", "报错", "错误码", "打不开", "崩溃", "卡死");
    private static final List<String> REFUND = List.of("退款", "退钱", "退费");
    private static final List<String> INVOICE = List.of("发票", "开票");
    private static final List<String> FAQ_HINT = List.of("政策", "怎么", "如何", "多久到账", "规则", "流程");

    private static final List<String> INVOICE_INFORMATION =
            List.of("下载", "保存", "在哪里", "抬头写错", "税号有误");

    public IntentDecision decide(String text) {
        if (containsAny(text, HANDOFF)) {
            return new IntentDecision(
                    IntentAction.HANDOFF,
                    TaskType.INTENT,
                    IssueType.HANDOFF,
                    List.of(),
                    DecisionReason.HANDOFF_KEYWORD);
        }
        if (containsAny(text, OUT_OF_SCOPE)) {
            return new IntentDecision(
                    IntentAction.REFUSE,
                    TaskType.INTENT,
                    IssueType.OUT_OF_SCOPE,
                    List.of(),
                    DecisionReason.OUT_OF_SCOPE);
        }
        if (containsAny(text, UNRESOLVED)) {
            return new IntentDecision(
                    IntentAction.DRAFT_TICKET,
                    TaskType.TICKET_EXTRACT,
                    IssueType.UNRESOLVED,
                    List.of(),
                    DecisionReason.UNRESOLVED);
        }
        if (containsAny(text, BUG)) {
            return new IntentDecision(
                    IntentAction.DRAFT_TICKET,
                    TaskType.TICKET_EXTRACT,
                    IssueType.BUG,
                    List.of(RequiredField.SUMMARY),
                    DecisionReason.BUG_TICKET);
        }
        if (containsAny(text, REFUND)) {
            return ticketDecision(text, IssueType.REFUND);
        }
        if (containsAny(text, INVOICE)) {
            return ticketDecision(text, IssueType.INVOICE);
        }
        return new IntentDecision(
                IntentAction.ANSWER,
                TaskType.FAQ_ANSWER,
                IssueType.FAQ,
                List.of(),
                DecisionReason.FAQ_DEFAULT);
    }

    private IntentDecision ticketDecision(String text, IssueType issueType) {
        boolean hasOrder = ORDER_ID.matcher(text).find() || text.contains("订单号");
        if (hasOrder) {
            return new IntentDecision(
                    IntentAction.DRAFT_TICKET,
                    TaskType.TICKET_EXTRACT,
                    issueType,
                    List.of(RequiredField.ORDER_ID),
                    issueType == IssueType.REFUND
                            ? DecisionReason.REFUND_TICKET
                            : DecisionReason.INVOICE_TICKET);
        }
        if (containsAny(text, FAQ_HINT)
                || (issueType == IssueType.INVOICE && containsAny(text, INVOICE_INFORMATION))) {
            return new IntentDecision(
                    IntentAction.ANSWER,
                    TaskType.FAQ_ANSWER,
                    issueType,
                    List.of(),
                    issueType == IssueType.REFUND
                            ? DecisionReason.REFUND_FAQ
                            : DecisionReason.INVOICE_FAQ);
        }
        return new IntentDecision(
                IntentAction.CLARIFY,
                TaskType.TICKET_EXTRACT,
                issueType,
                List.of(RequiredField.ORDER_ID),
                issueType == IssueType.REFUND
                        ? DecisionReason.REFUND_MISSING_ORDER
                        : DecisionReason.INVOICE_MISSING_ORDER);
    }

    private boolean containsAny(String text, List<String> keywords) {
        return keywords.stream().anyMatch(text::contains);
    }
}
