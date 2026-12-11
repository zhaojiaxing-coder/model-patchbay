from __future__ import annotations

import re
from dataclasses import dataclass

from .schema import Action

ORDER_ID_RE = re.compile(r"\b[A-Z]{1,4}[-]?\d{6,}\b")


@dataclass(frozen=True)
class PolicyDecision:
    action: Action
    task: str
    reason: str
    force_tier: str | None = None


class RulePolicy:
    """M3 baseline policy. M4 replaces this with the Java business service."""

    name = "rule"

    HANDOFF = ("转人工", "人工客服", "找人工", "投诉", "经理", "消协")
    OUT_OF_SCOPE = ("写诗", "写一首诗", "天气", "讲笑话", "翻译", "写代码")
    UNRESOLVED = ("没解决", "还是不行", "问了三次", "反复", "一直没")
    TICKET = {
        "refund": ("退款", "退钱", "退费"),
        "invoice": ("发票", "开票"),
        "bug": ("闪退", "报错", "错误码", "打不开", "崩溃", "卡死"),
    }
    FAQ_HINT = ("政策", "怎么", "如何", "多久到账", "规则", "流程")

    def decide(self, text: str, history: list[dict] | None = None) -> PolicyDecision:
        if any(keyword in text for keyword in self.HANDOFF):
            return PolicyDecision(Action.HANDOFF, "intent", "handoff_keyword")
        if any(keyword in text for keyword in self.OUT_OF_SCOPE):
            return PolicyDecision(Action.REFUSED, "intent", "out_of_scope")
        if any(keyword in text for keyword in self.UNRESOLVED):
            return PolicyDecision(Action.DRAFT_TICKET, "ticket_extract", "unresolved")

        for issue, keywords in self.TICKET.items():
            if not any(keyword in text for keyword in keywords):
                continue
            if issue == "bug":
                return PolicyDecision(Action.DRAFT_TICKET, "ticket_extract", "bug_ticket")
            has_order = bool(ORDER_ID_RE.search(text)) or "订单号" in text
            if has_order:
                return PolicyDecision(
                    Action.DRAFT_TICKET, "ticket_extract", f"{issue}_ticket"
                )
            if any(keyword in text for keyword in self.FAQ_HINT):
                return PolicyDecision(Action.AI_RESOLVED, "faq_answer", f"{issue}_faq")
            return PolicyDecision(Action.CLARIFY, "ticket_extract", f"{issue}_missing_order")

        return PolicyDecision(Action.AI_RESOLVED, "faq_answer", "faq_default")


class MultiSignalPolicy(RulePolicy):
    """Small multi-signal baseline: rule + failure/negative + long-text escalation."""

    name = "multi_signal"

    def decide(self, text: str, history: list[dict] | None = None) -> PolicyDecision:
        base = super().decide(text, history)
        if base.action == Action.AI_RESOLVED and any(
            signal in text for signal in ("还是", "但是", "一直", "没人管")
        ):
            return PolicyDecision(
                Action.DRAFT_TICKET, "ticket_extract", "negative_signal"
            )
        if base.action == Action.AI_RESOLVED and len(text) >= 40:
            return PolicyDecision(
                base.action, base.task, "long_text_escalate_model", force_tier="strong"
            )
        return base


def build_policy(name: str) -> RulePolicy:
    if name == "multi_signal":
        return MultiSignalPolicy()
    return RulePolicy()
