import { useRef, useState } from 'react'
import { cancelTicket, confirmTicket } from '../api/client'
import type { TicketView } from '../types'
import { Icon } from './Icon'

const fieldLabels: Record<string, string> = {
  order_id: '订单号',
  issue_type: '问题类型',
  priority: '优先级',
  contact: '联系方式',
  summary: '摘要',
}

// Only IssueType values that IntentPolicy uses for DRAFT_TICKET, plus TicketPriority.
const choices: Record<string, Record<string, string>> = {
  issue_type: { refund: '退款', invoice: '开票', bug: '故障反馈', unresolved: '未解决问题' },
  priority: { normal: '普通', high: '高' },
}

const lengths: Record<string, number> = { order_id: 64, contact: 255, summary: 200 }

function validate(fields: TicketView['fields']) {
  for (const [key, limit] of Object.entries(lengths)) {
    const value = fields[key]
    if (typeof value === 'string' && (value.length > limit || value.includes('\0'))) {
      return `${fieldLabels[key]}最多 ${limit} 个字符，不能包含空字符。`
    }
  }
  if (typeof fields.order_id === 'string' && !fields.order_id.trim()) return '订单号不能为空。'
  for (const [key, options] of Object.entries(choices)) {
    if (Object.hasOwn(fields, key) && !Object.hasOwn(options, String(fields[key]))) {
      return `请选择${fieldLabels[key]}。`
    }
  }
  if (fields.issue_type === 'refund' || fields.issue_type === 'invoice') {
    if (!String(fields.order_id ?? '').trim()) return '退款或开票需要填写订单号。'
  }
  if (Object.hasOwn(fields, 'summary') && !String(fields.summary ?? '').trim()) return '请填写问题摘要。'
  return null
}

type Decision = 'confirm' | 'cancel'

export function TicketCard({ ticketId, fields }: { ticketId: string | null; fields: TicketView['fields'] }) {
  const [draft, setDraft] = useState(fields)
  const [result, setResult] = useState<TicketView | null>(null)
  const [pending, setPending] = useState<Decision | null>(null)
  const [error, setError] = useState<string | null>(null)
  const pendingRef = useRef(false)
  const keys = useRef<Partial<Record<Decision, string>>>({})
  const editable = Boolean(ticketId && !result)
  const validation = editable ? validate(draft) : null

  function edit(key: string, next: string) {
    setDraft((previous) => ({ ...previous, [key]: !next && fields[key] == null ? fields[key] : next }))
    delete keys.current.confirm
    setError(null)
  }

  async function decide(action: Decision) {
    if (!ticketId || result || pendingRef.current || (action === 'confirm' && validation)) return
    pendingRef.current = true
    setPending(action)
    setError(null)
    const idempotencyKey = keys.current[action] ??= `ui-${action}-${crypto.randomUUID()}`
    try {
      // The business API merges edits and rejects explicit nulls such as an absent contact.
      const edits = Object.fromEntries(Object.keys(fieldLabels)
        .filter(key => typeof draft[key] === 'string' && draft[key] !== fields[key])
        .map(key => [key, draft[key]]))
      const view = action === 'confirm'
        ? await confirmTicket(ticketId, idempotencyKey, edits)
        : await cancelTicket(ticketId, idempotencyKey)
      setResult(view)
      if (action === 'confirm' && Object.keys(edits).some(
        (key) => edits[key] !== view.fields[key],
      )) {
        setError('工单已确认，但部分修改未保存。请核对返回的字段。')
      }
    } catch (reason) {
      const detail = reason instanceof Error ? reason.message : ''
      setError(`${action === 'confirm' ? '确认' : '取消'}失败，请重试。${detail}`)
    } finally {
      pendingRef.current = false
      setPending(null)
    }
  }

  function field(key: string, value: unknown) {
    if (!Object.hasOwn(fieldLabels, key) || (value != null && typeof value !== 'string')) {
      return value == null ? '—' : String(value)
    }
    const options = choices[key]
    if (!editable) return options && Object.hasOwn(options, String(value)) ? options[String(value)] : value || '—'
    const control = {
      'aria-label': fieldLabels[key],
      value: value ?? '',
      disabled: pending !== null,
      maxLength: lengths[key],
      onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>) =>
        edit(key, event.target.value),
    }
    if (options) {
      return (
        <select {...control}>
          {!Object.hasOwn(options, control.value) && <option value={control.value} disabled>请选择</option>}
          {Object.entries(options).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
        </select>
      )
    }
    return key === 'summary'
      ? <textarea {...control} rows={3} />
      : <input {...control} placeholder={key === 'contact' ? '手机号或邮箱（选填）' : '输入订单号'} />
  }

  return (
    <section className="ticket-card" tabIndex={-1} aria-label="工单" aria-busy={pending !== null}>
      <div className="section-head">
        <h2><Icon name="ticket" />关联工单</h2>
        <span className="badge" role="status">
          {result?.status === 'CONFIRMED' ? '已确认' : result?.status === 'CANCELLED' ? '已取消' : result?.status ?? '草稿'}
        </span>
      </div>
      {editable && <p className="muted">请核对信息，确认时会保存修改。</p>}
      <dl className="fields">
        {Object.entries(result?.fields ?? draft).map(([key, value]) => (
          <div key={key} className={Object.hasOwn(choices, key) ? 'half' : undefined}>
            <dt>{Object.hasOwn(fieldLabels, key) ? fieldLabels[key] : key}</dt>
            <dd>{field(key, value)}</dd>
          </div>
        ))}
      </dl>
      {(validation || error) && <p className="error" role="alert">{validation ?? error}</p>}
      {editable && (
        <div className="ticket-actions">
          <button type="button" aria-label="确认草稿" onClick={() => void decide('confirm')} disabled={pending !== null || !!validation}>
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
