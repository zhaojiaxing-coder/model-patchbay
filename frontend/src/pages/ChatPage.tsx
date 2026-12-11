import { useEffect, useRef, useState } from 'react'
import {
  ApiError,
  asSendMessageResponse,
  cancelTicket,
  confirmTicket,
  createSession,
  requestHandoff,
  streamMessage,
} from '../api/client'
import type { Action } from '../types'

type Status = 'idle' | 'sending' | 'streaming' | 'completed' | 'incomplete' | 'error'

interface Message {
  role: 'user' | 'assistant'
  content: string
  action?: Action
}

export function ChatPage() {
  const [sessionId, setSessionId] = useState<string | null>(null)
  const [messages, setMessages] = useState<Message[]>([])
  const [input, setInput] = useState('')
  const [status, setStatus] = useState<Status>('sending')
  const [error, setError] = useState<string | null>(null)
  const [ticketFields, setTicketFields] = useState<Record<string, unknown> | null>(null)
  const [ticketId, setTicketId] = useState<string | null>(null)
  const [ticketStatus, setTicketStatus] = useState<string | null>(null)
  const [handoffState, setHandoffState] = useState('none')
  const [requestId, setRequestId] = useState<string | null>(null)

  const turnRef = useRef(0)
  const abortRef = useRef<AbortController | null>(null)
  const sessionRef = useRef<string | null>(null)

  useEffect(() => {
    createSession()
      .then((response) => {
        setSessionId(response.sessionId)
        sessionRef.current = response.sessionId
        setStatus('idle')
      })
      .catch((reason) => {
        setError(reason instanceof Error ? reason.message : String(reason))
        setStatus('error')
      })
  }, [])

  const handoffActive = handoffState !== 'none'

  async function send() {
    const text = input.trim()
    const sid = sessionRef.current
    if (!text || !sid || status === 'streaming' || handoffActive) {
      return
    }
    const turnId = turnRef.current + 1
    const idempotencyKey = crypto.randomUUID()
    setInput('')
    setError(null)
    setStatus('streaming')
    setMessages((previous) => [
      ...previous,
      { role: 'user', content: text },
      { role: 'assistant', content: '' },
    ])

    const controller = new AbortController()
    abortRef.current = controller
    try {
      await streamMessage(
        sid,
        { turnId, content: text, idempotencyKey },
        (event) => {
          if (event.event === 'delta') {
            const chunk = String(event.data.content ?? '')
            setMessages((previous) => appendToLastAssistant(previous, chunk))
          } else if (event.event === 'error') {
            setError(String(event.data.message ?? event.data.code ?? 'stream error'))
          } else if (event.event === 'done') {
            if (event.data.incomplete) {
              setStatus('incomplete')
              return
            }
            const response = asSendMessageResponse(
              (event.data.response ?? {}) as Record<string, unknown>,
            )
            setMessages((previous) => replaceLastAssistant(previous, response.reply))
            setTicketFields(response.ticketFields ?? null)
            setTicketId(response.ticketId ?? null)
            setTicketStatus(null)
            setHandoffState(response.handoffState ?? 'none')
            setRequestId(response.gatewayRequestId ?? null)
            if (response.gatewayRequestId) {
              localStorage.setItem('lastGatewayRequestId', response.gatewayRequestId)
            }
            setStatus('completed')
            turnRef.current = turnId
          }
        },
        controller.signal,
      )
    } catch (reason) {
      if ((reason as Error).name === 'AbortError') {
        setStatus('idle')
        return
      }
      setError(
        reason instanceof ApiError ? `${reason.code}: ${reason.message}` : String(reason),
      )
      setStatus('error')
    } finally {
      abortRef.current = null
    }
  }

  function cancel() {
    abortRef.current?.abort()
  }

  async function decideTicket(action: 'confirm' | 'cancel') {
    if (!ticketId) {
      return
    }
    try {
      const view =
        action === 'confirm'
          ? await confirmTicket(ticketId, `ui-confirm-${crypto.randomUUID()}`)
          : await cancelTicket(ticketId, `ui-cancel-${crypto.randomUUID()}`)
      setTicketStatus(view.status)
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : String(reason))
    }
  }

  async function handoff() {
    const sid = sessionRef.current
    if (!sid) {
      return
    }
    try {
      const response = await requestHandoff(
        sid,
        turnRef.current + 1,
        '用户请求转人工',
        `ui-handoff-${crypto.randomUUID()}`,
      )
      setHandoffState(response.handoffState)
      setMessages((previous) => [
        ...previous,
        { role: 'assistant', content: '已为你转接人工客服，请稍候。', action: 'HANDOFF' },
      ])
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : String(reason))
    }
  }

  return (
    <section className="chat-layout">
      <div className="panel chat-panel">
        <header className="panel-header">
          <div>
            <h1>Model Patchbay</h1>
            <p className="muted">客服会话 · 流式回复 · 草稿工单</p>
          </div>
          <span className={`status status-${status}`}>{status}</span>
        </header>

        <div className="session-line">
          <span>session</span>
          <code>{sessionId ?? 'creating…'}</code>
          {requestId && <span className="muted">trace: {requestId}</span>}
        </div>

        <div className="messages">
          {messages.length === 0 && (
            <p className="empty">试试「退款多久到账？」或「订单 FS20261212001 申请退款」。</p>
          )}
          {messages.map((message, index) => (
            <article key={index} className={`bubble bubble-${message.role}`}>
              <span className="bubble-role">{message.role === 'user' ? '你' : 'AI'}</span>
              <p>{message.content || '…'}</p>
              {message.action && <span className="action-tag">{message.action}</span>}
            </article>
          ))}
        </div>

        {ticketFields && (
          <div className="ticket-card">
            <div className="ticket-head">
              <strong>工单</strong>
              <span>{ticketStatus ?? 'DRAFT'}</span>
            </div>
            <dl>
              {Object.entries(ticketFields).map(([key, value]) => (
                <div key={key}>
                  <dt>{key}</dt>
                  <dd>{value == null ? '—' : String(value)}</dd>
                </div>
              ))}
            </dl>
            {ticketId && !ticketStatus && (
              <div className="ticket-actions">
                <button type="button" onClick={() => decideTicket('confirm')}>
                  确认草稿
                </button>
                <button type="button" className="ghost" onClick={() => decideTicket('cancel')}>
                  取消
                </button>
              </div>
            )}
          </div>
        )}

        {handoffState !== 'none' && (
          <p className="handoff">转人工状态：{handoffState}</p>
        )}
        {error && <p className="error">{error}</p>}

        <div className="composer">
          <textarea
            value={input}
            onChange={(event) => setInput(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.shiftKey) {
                event.preventDefault()
                void send()
              }
            }}
            placeholder={handoffActive ? '已转人工，请等待坐席接入。' : '输入客户问题…'}
            rows={2}
            disabled={handoffActive}
          />
          <div className="composer-actions">
            <button
              type="button"
              className="ghost"
              onClick={handoff}
              disabled={handoffActive}
            >
              转人工
            </button>
            {status === 'streaming' ? (
              <button type="button" onClick={cancel}>
                停止
              </button>
            ) : (
              <button
                type="button"
                onClick={send}
                disabled={!input.trim() || handoffActive}
              >
                发送
              </button>
            )}
          </div>
        </div>
      </div>
    </section>
  )
}

function appendToLastAssistant(messages: Message[], chunk: string): Message[] {
  const copy = [...messages]
  const last = copy[copy.length - 1]
  if (last?.role === 'assistant') {
    copy[copy.length - 1] = { ...last, content: last.content + chunk }
  }
  return copy
}

function replaceLastAssistant(messages: Message[], content: string): Message[] {
  const copy = [...messages]
  const last = copy[copy.length - 1]
  if (last?.role === 'assistant') {
    copy[copy.length - 1] = { ...last, content }
  }
  return copy
}
