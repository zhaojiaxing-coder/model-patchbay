"""Plan §7.1: changing the live index must invalidate a business replay."""

import httpx
import pytest

from eval.worker import Run, StopRun


@pytest.mark.asyncio
@pytest.mark.parametrize("change", [{}, {"publication": 3}, {"mode": "hybrid"}, {"version": "v2"}])
async def test_check_knowledge_rejects_drift_even_after_rollback(change):
    identity = {"version": "v1", "publication": 1, "mode": "lucene"}

    def handle(request):
        assert request.url.path == "/api/evaluations/replay-input"
        return httpx.Response(200, json={"success": True, "data": identity | change})

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(handle), base_url="http://test"
    ) as client:
        run = Run(client, "/internal/", {"config": {"knowledge": identity}})
        if change:
            with pytest.raises(StopRun, match="knowledge_changed"):
                await run.check_knowledge()
        else:
            await run.check_knowledge()
