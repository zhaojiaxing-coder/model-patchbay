from enum import StrEnum


class Tier(StrEnum):
    CHEAP = "cheap"
    STRONG = "strong"


class Task(StrEnum):
    FAQ_ANSWER = "faq_answer"
    TICKET_EXTRACT = "ticket_extract"
    INTENT = "intent"


class TraceStatus(StrEnum):
    GUARDRAIL_PAYMENT_CARD = "guardrail_payment_card"
    OK = "ok"
    OK_INCOMPLETE = "ok_incomplete"
    OK_UNKNOWN_USAGE = "ok_unknown_usage"
    INCOMPLETE_UNKNOWN_USAGE = "incomplete_unknown_usage"
    PROVIDER_ERROR = "provider_error"
    INTERNAL_ERROR = "internal_error"
    CANCELLED = "cancelled"
    UPSTREAM_ERROR = "upstream_error"
    MISSING_DONE = "missing_done"
    FALLBACK_UNAVAILABLE = "fallback_unavailable"
    RATE_LIMITED = "provider_rate_limited"
    CIRCUIT_OPEN = "provider_circuit_open"
    PROVIDER_REJECTED = "provider_rejected"
    CONTROL_UNAVAILABLE = "outbound_control_unavailable"


class AttemptStatus(StrEnum):
    RESERVED = "RESERVED"
    SETTLED = "SETTLED"
    RELEASED = "RELEASED"
    UNKNOWN = "UNKNOWN"


class IdempotencyStatus(StrEnum):
    IN_PROGRESS = "in_progress"
    COMPLETED = "completed"


class UsageSource(StrEnum):
    PROVIDER = "provider"
    ESTIMATED = "estimated"
    UNKNOWN = "unknown"


class StreamEventKind(StrEnum):
    DELTA = "delta"
    DONE = "done"
    ERROR = "error"


class Workload(StrEnum):
    EVALUATION = "evaluation"
    INTERACTIVE = "interactive"

    @classmethod
    def for_scope(cls, scope: str) -> "Workload":
        return cls.EVALUATION if scope.startswith("eval_") else cls.INTERACTIVE
