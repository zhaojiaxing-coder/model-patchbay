import { useEffect, useState, type Dispatch, type SetStateAction } from 'react'
import { Experiments, Retrieval, Strategy } from './Experiments'
import { Icon } from '../components/Icon'
import { getTrace } from '../api/client'
import { rememberTrace } from '../traceHistory'
import type { Trace } from '../types'

export function GatewayPage({ history, setHistory, onChat }: {
  onChat: () => void
  history: string[]
  setHistory: Dispatch<SetStateAction<string[]>>
}) {
  const [section, setSection] = useState('调用明细')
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
    <section className="page gateway-panel">
      <header className="page-heading">
        <h1>网关面板</h1>
        <nav className="subnav" aria-label="网关视图">
          {(import.meta.env.VITE_EXPERIMENTS === 'off' ? ['调用明细'] : ['调用明细','评测任务','检索对比','策略报告']).map(label =>
            <button key={label} aria-pressed={section === label} onClick={() => setSection(label)}>{label}</button>)}
        </nav>
      </header>
      {section === '评测任务' && <Experiments open={id => {load(id); setSection('调用明细')}} />}
      {section === '检索对比' && <Retrieval />}
      {section === '策略报告' && <Strategy />}
      {section === '调用明细' && <div className="gateway-layout">
        <section className="panel trace-history" aria-label="最近请求">
          <h2>最近请求</h2>
          <p className="muted">仅在本浏览器保留最近 20 个请求 ID。</p>
          <form className="trace-form" onSubmit={(event) => {
            event.preventDefault()
            load(requestId)
          }}>
            <input
              aria-label="请求 ID"
              value={requestId}
              onChange={(event) => setRequestId(event.target.value)}
              placeholder="输入请求 ID"
            />
            <button type="submit" disabled={!requestId.trim() || (loading && query.id === requestId.trim())}>
              查询
            </button>
          </form>
          {history.length === 0 ? <p className="empty">暂无最近请求，可输入 ID 查询。</p> : (
            <ul>
              {history.map((id) => (
                <li key={id}>
                  <button type="button" className="trace-id" aria-label={`查询 Trace ${id}`}
                    aria-pressed={query?.id === id}
                    disabled={loading && query.id === id}
                    onClick={() => load(id)}>
                    <code>{id}</code>
                  </button>
                  <button type="button" className="remove" aria-label={`删除历史 ${id}`}
                    title="移除本地记录" onClick={() => remove(id)}>
                    <Icon name="close" size={16} />
                  </button>
                </li>
              ))}
            </ul>
          )}
        </section>
        <section className="panel trace-detail" aria-label="Trace 详情">
          <header className="panel-header">
            <h2><Icon name="activity" />Trace 详情</h2>
            <a href="https://gitee.com/have-a-cup-of-java11/model-patchbay/blob/main/services/gateway/eval/README.md"
              target="_blank" rel="noreferrer">
              离线评测说明<Icon name="external" size={15} />
            </a>
          </header>
          {loading && <p className="empty" role="status">正在查询 Trace…</p>}
          {error && query && (
            <div className="empty">
              <div className="error" role="alert">查询失败。{error}</div>
              <p>请核对请求 ID，也可以稍后重试。</p>
              <code>{query.id}</code>
              <button type="button" className="ghost" onClick={() => load(query.id)}>重新查询</button>
            </div>
          )}
          {!query && (
            <div className="empty">
              <span className="symbol"><Icon name="activity" size={26} /></span>
              <h2>选择一条请求查看详情</h2>
              <p>输入请求 ID，或在客服会话中发送一条常见问题。</p>
              <button type="button" className="ghost" onClick={onChat}>前往客服会话</button>
            </div>
          )}
          {trace && <TraceDetails trace={trace} />}
        </section>
      </div>}
    </section>
  )
}

const statuses = new Map([
  ['ok', '已完成'], ['completed', '已完成'], ['ok_incomplete', '回复不完整'],
  ['ok_unknown_usage', '已完成，用量未知'], ['incomplete_unknown_usage', '回复不完整，用量未知'],
  ['guardrail_payment_card', '银行卡号拦截'], ['cancelled', '已取消'],
  ['provider_error', '供应商错误'], ['internal_error', '内部错误'], ['upstream_error', '上游错误'],
  ['missing_done', '缺少结束帧'], ['fallback_unavailable', '回退不可用'],
])

function TraceDetails({ trace }: { trace: Trace }) {
  const status = statuses.get(trace.status) ?? trace.status
  const metrics = [
    ['记录成本', `${trace.total_cost.toFixed(6)} ${trace.currency}`],
    ['总延迟', trace.latency_ms == null ? '—' : `${trace.latency_ms} ms`],
  ]
  const details = [
    ['任务类型', trace.task], ['路由原因', trace.route_reason], ['供应商', trace.provider],
    ['模型', trace.model], ['提示词版本', trace.prompt_version], ['会话 ID', trace.session_id],
    ['创建时间', trace.created_at],
  ]
  return (
    <div className="trace-card">
      <div className="trace-title">
        <code>{trace.request_id}</code>
        <span role="status" className="badge" title={trace.status}>{status}</span>
      </div>
      <dl className="metrics">
        {metrics.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value}</dd></div>)}
      </dl>
      {trace.status.includes('unknown_usage') && <p className="warning">用量未知，记录成本并非最终结算金额。</p>}
      {!!trace.attempts?.length && <section className="attempts">
        <h2>调用尝试 · 微元</h2>
        {trace.attempts.map(a => <div key={a.attempt_no}>
          <strong>{a.attempt_no > 1 ? '回退' : '首选'} · {a.model}</strong>
          <span>{a.status} · {Math.max(0, Date.parse(a.updated_at)-Date.parse(a.created_at))} ms</span>
          <p>预留 {a.reserved_micros}　实扣 {a.settled_micros ?? (a.status === 'RELEASED' ? '已释放' : '待对账')}　其中超额 {a.overage_micros}</p>
        </div>)}
      </section>}
      <dl className="trace-rows">
        {details.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value || '—'}</dd></div>)}
      </dl>
    </div>
  )
}
