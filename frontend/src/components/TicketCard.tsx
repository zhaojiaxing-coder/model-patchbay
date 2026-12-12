import { useRef, useState } from 'react'
import { cancelTicket, confirmTicket } from '../api/client'
import type { TicketView } from '../types'

const fieldLabels: Record<string, string> = {
  order_id: '订单号',
  issue_type: '问题类型',
  priority: '优先级',
  contact: '联系方式',
  summary: '摘要',
}

type Decision = 'confirm' | 'cancel'

export function TicketCard({ ticketId, fields }: { ticketId: string | null; fields: TicketView['fields'] }) {
  const [draft, setDraft] = useState(fields)
  const [result, setResult] = useState<TicketView | null>(null)
  const [pending, setPending] = useState<Decision | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [unsaved, setUnsaved] = useState(false)
  const pendingRef = useRef(false)
  const keys = useRef<Partial<Record<Decision, string>>>({})

  async function decide(action: Decision) {
    if (!ticketId || result || pendingRef.current) return
    pendingRef.current = true
    setPending(action)
    setError(null)
    const idempotencyKey = keys.current[action] ??= `ui-${action}-${crypto.randomUUID()}`
    try {
      const view = action === 'confirm'
        ? await confirmTicket(ticketId, idempotencyKey, draft)
        : await cancelTicket(ticketId, idempotencyKey)
      setResult(view)
      setUnsaved(action === 'confirm' && Object.keys(draft).some(
        (key) => Object.hasOwn(fieldLabels, key) && draft[key] !== fields[key] && draft[key] !== view.fields[key],
      ))
    } catch (reason) {
      const detail = reason instanceof Error ? reason.message : ''
      setError(`${action === 'confirm' ? '确认' : '取消'}失败，请重试。${detail}`)
    } finally {
      pendingRef.current = false
      setPending(null)
    }
  }

  const editable = Boolean(ticketId && !result)
  const status = result?.status
  return (
    <section className="ticket-card" aria-label="工单" aria-busy={pending !== null}>
      <div className="ticket-head">
        <strong>工单</strong>
        <span role="status">
          {status === 'CONFIRMED' ? '已确认' : status === 'CANCELLED' ? '已取消' : status ?? '草稿'}
        </span>
      </div>
      {editable && <p className="muted">可修改本地草稿。当前服务只确认工单状态，修改内容可能不会保存。</p>}
      <dl>
        {Object.entries(result?.fields ?? draft).map(([key, value]) => {
          const hasLabel = Object.hasOwn(fieldLabels, key)
          const label = hasLabel ? fieldLabels[key] : key
          return (
            <div key={key}>
              <dt>{label}</dt>
              <dd>
                {editable && hasLabel && (value == null || typeof value === 'string') ? (
                  <input
                    aria-label={label}
                    value={value ?? ''}
                    disabled={pending !== null}
                    onChange={(event) => {
                      const next = event.target.value
                      setDraft((previous) => ({ ...previous, [key]: next }))
                      delete keys.current.confirm
                    }}
                  />
                ) : value == null ? '—' : String(value)}
              </dd>
            </div>
          )
        })}
      </dl>
      {unsaved && <p className="muted" role="status">工单已确认，字段修改未保存。上方显示服务端的字段。</p>}
      {error && <p className="error" role="alert">{error}</p>}
      {editable && (
        <div className="ticket-actions">
          <button type="button" aria-label="确认草稿" onClick={() => void decide('confirm')} disabled={pending !== null}>
            {pending === 'confirm' ? '正在确认…' : '确认草稿'}
          </button>
          <button type="button" aria-label="取消草稿" className="ghost" onClick={() => void decide('cancel')} disabled={pending !== null}>
            {pending === 'cancel' ? '正在取消…' : '取消草稿'}
          </button>
        </div>
      )}
    </section>
  )
}
