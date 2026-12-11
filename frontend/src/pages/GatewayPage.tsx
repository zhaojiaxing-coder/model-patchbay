import { useEffect, useState } from 'react'
import { getTrace } from '../api/client'
import type { Trace } from '../types'

export function GatewayPage({ active }: { active: boolean }) {
  const [requestId, setRequestId] = useState(
    () => localStorage.getItem('lastGatewayRequestId') ?? '',
  )
  const [trace, setTrace] = useState<Trace | null>(null)
  const [error, setError] = useState<string | null>(null)

  async function load(id = requestId) {
    if (!id.trim()) {
      return
    }
    setError(null)
    try {
      setTrace(await getTrace(id.trim()))
    } catch (reason) {
      setTrace(null)
      setError(reason instanceof Error ? reason.message : String(reason))
    }
  }

  useEffect(() => {
    if (!active) {
      return
    }
    const latest = localStorage.getItem('lastGatewayRequestId') ?? ''
    setRequestId(latest)
    if (latest) {
      void load(latest)
    }
  }, [active])

  return (
    <section className="panel gateway-panel">
      <header className="panel-header">
        <div>
          <h1>网关面板</h1>
          <p className="muted">真实 Trace · 路由原因 · 成本 · 延迟</p>
        </div>
      </header>

      <div className="trace-form">
        <input
          value={requestId}
          onChange={(event) => setRequestId(event.target.value)}
          placeholder="request_id，例如 req_…"
        />
        <button type="button" onClick={() => void load()}>
          查询
        </button>
      </div>

      {error && <p className="error">{error}</p>}

      {trace ? (
        <div className="trace-card">
          <dl>
            <Row label="request" value={trace.request_id} />
            <Row label="status" value={trace.status} />
            <Row label="task" value={trace.task ?? '—'} />
            <Row label="route" value={trace.route_reason ?? '—'} />
            <Row label="provider" value={trace.provider ?? '—'} />
            <Row label="model" value={trace.model ?? '—'} />
            <Row label="cost" value={`${trace.total_cost.toFixed(6)} ${trace.currency}`} />
            <Row label="latency" value={`${trace.latency_ms ?? 0} ms`} />
            <Row label="prompt" value={trace.prompt_version ?? '—'} />
            <Row label="session" value={trace.session_id ?? '—'} />
          </dl>
        </div>
      ) : (
        <p className="empty">先在聊天页发一条消息，或输入 request_id 查询。</p>
      )}

      <p className="muted">
        评测对比来自 M3 离线报告，见仓库{' '}
        <a
          href="https://gitee.com/have-a-cup-of-java11/model-patchbay/blob/main/services/gateway/eval/README.md"
          target="_blank"
          rel="noreferrer"
        >
          services/gateway/eval
        </a>
        。面板不展示伪造指标。
      </p>
    </section>
  )
}

function Row({ label, value }: { label: string; value: string }) {
  return (
    <div>
      <dt>{label}</dt>
      <dd>{value}</dd>
    </div>
  )
}
