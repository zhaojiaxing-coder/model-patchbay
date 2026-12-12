from app.enums import AttemptStatus, Task, Tier, TraceStatus, UsageSource


def test_gateway_enums_preserve_wire_values():
    assert Tier.CHEAP == "cheap"
    assert Tier.STRONG == "strong"
    assert Task.FAQ_ANSWER == "faq_answer"
    assert Task.TICKET_EXTRACT == "ticket_extract"
    assert Task.INTENT == "intent"
    assert AttemptStatus.RESERVED == "RESERVED"
    assert AttemptStatus.SETTLED == "SETTLED"
    assert TraceStatus.OK_UNKNOWN_USAGE == "ok_unknown_usage"
    assert UsageSource.PROVIDER == "provider"
    assert UsageSource.UNKNOWN == "unknown"
