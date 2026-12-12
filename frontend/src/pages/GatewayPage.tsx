import { useEffect, useState, type Dispatch, type SetStateAction } from 'react'
import { getTrace } from '../api/client'
import { rememberTrace } from '../traceHistory'
import type { Trace } from '../types'

export function GatewayPage({ history, setHistory }: {
  history: string[]
  setHistory: Dispatch<SetStateAction<string[]>>
}) {
  const [requestId, setRequestId] = useState(history[0] ?? '')
  const [query, setQuery] = useState(() => history[0] ? { id: history[0] } : null)
  const [trace, setTrace] = useState<Trace | null>(null)
  const [error, setError] = useState<string | null>(null)
  const loading = query !== null && !trace && !error

  function load(value: string) {
    const id = value.trim()
    if (!id) return
    setRequestId(id)
    setTrace(null)
    setError(null)
    setQuery({ id })
  }

  function remove(id: string) {
    setHistory((previous) => previous.filter((item) => item !== id))
    if (requestId.trim() === id) setRequestId('')
    if (query?.id === id) {
      setQuery(null)
      setTrace(null)
      setError(null)
    }
  }

  useEffect(() => {
    if (!query) return
    const controller = new AbortController()
    getTrace(query.id, controller.signal)
      .then((response) => {
        if (controller.signal.aborted) return
        setTrace(response)
        setHistory((previous) => rememberTrace(previous, response.request_id))
      })
      .catch((reason) => {
        if (controller.signal.aborted) return
        setError(reason instanceof Error ? reason.message : String(reason))
      })
    return () => controller.abort()
  }, [query, setHistory])

  return (
    <section className="panel gateway-panel">
      <header className="panel-header">
        <div>
          <h1>网关面板</h1>
          <p className="muted">真实 Trace · 路由原因 · 成本 · 延迟</p>
        </div>
      </header>

      <form className="trace-form" onSubmit={(event) => {
        event.preventDefault()
        load(requestId)
      }}>
        <input
          aria-label="请求 ID"
          value={requestId}
          onChange={(event) => setRequestId(event.target.value)}
          placeholder="request_id，例如 req_…"
        />
        <button type="submit" disabled={!requestId.trim() || (loading && query.id === requestId.trim())}>
          查询
        </button>
      </form>

      <section className="trace-history" aria-label="最近请求">
        <h2>最近请求</h2>
        {history.length === 0 ? <p className="empty">暂无最近请求。</p> : (
          <ul>
            {history.map((id) => (
              <li key={id}>
                <button
                  type="button"
                  className="ghost trace-id"
                  aria-label={`查询 Trace ${id}`}
                  aria-pressed={query?.id === id}
                  disabled={loading && query.id === id}
                  onClick={() => load(id)}
                >
                  <code>{id}</code>
                </button>
                <button type="button" className="ghost" aria-label={`删除历史 ${id}`} onClick={() => remove(id)}>
                  移除
                </button>
              </li>
            ))}
          </ul>
        )}
      </section>

      {loading && <p className="muted" role="status">正在查询 Trace…</p>}
      {error && <p className="error" role="alert">查询失败。{error}</p>}
      {!query && <p className="empty">先在聊天页发一条消息，或输入 request_id 查询。</p>}

      {trace && (
        <div className="trace-card">
          <dl>
            <Row label="request" value={trace.request_id} />
            <Row label="status" value={trace.status} />
            <Row label="task" value={trace.task ?? '—'} />
            <Row label="route" value={trace.route_reason ?? '—'} />
            <Row label="provider" value={trace.provider ?? '—'} />
            <Row label="model" value={trace.model ?? '—'} />
            <Row label="cost" value={`${trace.total_cost.toFixed(6)} ${trace.currency}`} />
            <Row label="latency" value={trace.latency_ms == null ? '—' : `${trace.latency_ms} ms`} />
            <Row label="prompt" value={trace.prompt_version ?? '—'} />
            <Row label="session" value={trace.session_id ?? '—'} />
            <Row label="created" value={trace.created_at ?? '—'} />
          </dl>
        </div>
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
        。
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
