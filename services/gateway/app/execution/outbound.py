"""One admission attempt. The caller owns transport-specific retry decisions."""

from collections.abc import Awaitable, Callable
from typing import Any

from app.enums import TraceStatus, Workload
from app.ledger import Ledger
from app.resilience import OutboundControlUnavailable, OutboundDenied, Permit, Resilience
from app.routing.attempts import AttemptPlan


async def reserve_and_acquire(
    plan: AttemptPlan,
    *,
    ledger: Ledger,
    run: Callable[..., Awaitable[Any]],
    resilience: Resilience,
    task: str,
    scope: str,
    request_id: str,
    currency: str,
    rejection_trace: Callable[[str], dict[str, Any]],
    idempotency_key: str | None = None,
    denial_status: TraceStatus | None = None,
) -> Permit:
    """StreamIO shields pending DB work. Ordinary calls also own an idempotency key."""
    claim = {} if idempotency_key is None else {"idempotency_key": idempotency_key}
    await run(ledger.reserve, **claim, **plan.reservation(scope, request_id, currency))

    async def release(code: str) -> None:
        await run(
            ledger.release,
            request_id=request_id,
            attempt_no=plan.attempt_no,
            trace=rejection_trace(code),
            **claim,
        )

    try:
        return await resilience.acquire(
            task, plan.route.provider, plan.route.model, workload=Workload.for_scope(scope)
        )
    except OutboundDenied as denied:
        await release(denial_status or denied.code)
        raise
    except Exception as unavailable:
        await release(TraceStatus.CONTROL_UNAVAILABLE)
        raise OutboundControlUnavailable from unavailable
