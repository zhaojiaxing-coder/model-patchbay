package com.modelpatchbay.business.application;

import com.modelpatchbay.business.domain.intent.*;

import com.modelpatchbay.business.common.FieldNames;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class IntentPolicy {

    private static final Pattern ORDER_ID = Pattern.compile("\\b[A-Z]{1,4}-?\\d{6,}\\b");

    private static final List<String> HANDOFF = List.of("转人工", "人工客服", "找人工", "投诉", "经理", "消协");
    private static final List<String> OUT_OF_SCOPE = List.of("写诗", "写一首诗", "天气", "讲笑话", "翻译", "写代码");
    private static final List<String> UNRESOLVED = List.of("没解决", "还是不行", "问了三次", "反复", "一直没");
    private static final List<String> BUG = List.of("闪退", "报错", "错误码", "打不开", "崩溃", "卡死");
    private static final List<String> REFUND = List.of("退款", "退钱", "退费");
    private static final List<String> INVOICE = List.of("发票", "开票");
    private static final List<String> FAQ_HINT = List.of("政策", "怎么", "如何", "多久到账", "规则", "流程");

    private static final List<String> INVOICE_INFORMATION = List.of(
            "下载", "保存", "在哪里", "抬头写错", "税号有误");

    public IntentDecision decide(String text) {
        if (containsAny(text, HANDOFF)) {
            return new IntentDecision(
                    Action.HANDOFF, TaskType.INTENT.value(), IssueType.HANDOFF.value(),
                    List.of(), "handoff_keyword"
            );
        }
        if (containsAny(text, OUT_OF_SCOPE)) {
            return new IntentDecision(
                    Action.REFUSE, TaskType.INTENT.value(), IssueType.OUT_OF_SCOPE.value(),
                    List.of(), "out_of_scope"
            );
        }
        if (containsAny(text, UNRESOLVED)) {
            return new IntentDecision(
                    Action.DRAFT_TICKET, TaskType.TICKET_EXTRACT.value(),
                    IssueType.UNRESOLVED.value(), List.of(), "unresolved"
            );
        }
        if (containsAny(text, BUG)) {
            return new IntentDecision(
                    Action.DRAFT_TICKET, TaskType.TICKET_EXTRACT.value(),
                    IssueType.BUG.value(), List.of(FieldNames.SUMMARY), "bug_ticket"
            );
        }
        if (containsAny(text, REFUND)) {
            return ticketDecision(text, IssueType.REFUND.value());
        }
        if (containsAny(text, INVOICE)) {
            return ticketDecision(text, IssueType.INVOICE.value());
        }
        return new IntentDecision(
                Action.ANSWER, TaskType.FAQ_ANSWER.value(), IssueType.FAQ.value(),
                List.of(), "faq_default"
        );
    }

    private IntentDecision ticketDecision(String text, String issueType) {
        boolean hasOrder = ORDER_ID.matcher(text).find() || text.contains("订单号");
        if (hasOrder) {
            return new IntentDecision(
                    Action.DRAFT_TICKET, TaskType.TICKET_EXTRACT.value(), issueType,
                    List.of(FieldNames.ORDER_ID), issueType + "_ticket"
            );
        }
        if (containsAny(text, FAQ_HINT)
                || (IssueType.INVOICE.value().equals(issueType) && containsAny(text, INVOICE_INFORMATION))) {
            return new IntentDecision(
                    Action.ANSWER, TaskType.FAQ_ANSWER.value(), issueType,
                    List.of(), issueType + "_faq"
            );
        }
        return new IntentDecision(
                Action.CLARIFY, TaskType.TICKET_EXTRACT.value(), issueType,
                List.of(FieldNames.ORDER_ID), issueType + "_missing_order"
        );
    }

    private boolean containsAny(String text, List<String> keywords) {
        return keywords.stream().anyMatch(text::contains);
    }
}
