import { useEffect, useRef, useState } from 'react'
import {
  ApiError,
  asSendMessageResponse,
  createSession,
  requestHandoff,
  streamMessage,
} from '../api/client'
import { TicketCard } from '../components/TicketCard'
import type { Action } from '../types'

const statusText = {
  idle: '等待输入',
  sending: '正在创建会话',
  streaming: '正在回复',
  completed: '回复完成',
  incomplete: '回复未完成',
  cancelled: '已停止回复',
  error: '请求失败',
}

type Status = keyof typeof statusText
const PAYMENT_CARD_CODE = 'guardrail_payment_card'

interface Message {
  role: 'user' | 'assistant'
  content: string
  action?: Action
  incomplete?: boolean
}

export function ChatPage({ onTrace }: { onTrace?: (id: string) => void }) {
  const [sessionId, setSessionId] = useState<string | null>(null)
  const [messages, setMessages] = useState<Message[]>([])
  const [input, setInput] = useState('')
  const [status, setStatus] = useState<Status>('sending')
  const [error, setError] = useState<string | null>(null)
  const [ticketFields, setTicketFields] = useState<Record<string, unknown> | null>(null)
  const [ticketId, setTicketId] = useState<string | null>(null)
  const [handoffState, setHandoffState] = useState('none')
  const [handoffPending, setHandoffPending] = useState(false)
  const handoffPendingRef = useRef(false)
  const [requestId, setRequestId] = useState<string | null>(null)

  const turnRef = useRef(0)
  const abortRef = useRef<AbortController | null>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
  const composerRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    let mounted = true
    createSession()
      .then((response) => {
        if (!mounted) return
        setSessionId(response.sessionId)
        setStatus('idle')
      })
      .catch((reason) => {
        if (!mounted) return
        setError(`会话创建失败，请刷新后重试。${reason instanceof Error ? reason.message : ''}`)
        setStatus('error')
      })

    return () => {
      mounted = false
      abortRef.current?.abort()
    }
  }, [])

  const handoffActive = handoffState !== 'none'

  async function send() {
    const text = input.trim()
    if (!text || !sessionId || abortRef.current || handoffActive || handoffPendingRef.current) {
      return
    }
    const turnId = turnRef.current + 1
    const idempotencyKey = crypto.randomUUID()
    const controller = new AbortController()
    abortRef.current = controller
    setInput('')
    setError(null)
    setStatus('streaming')
    setMessages((previous) => [
      ...previous,
      { role: 'user', content: text },
      { role: 'assistant', content: '' },
    ])

    let partial = ''
    let terminal: Record<string, unknown> | undefined
    let streamError: ApiError | undefined
    try {
      await streamMessage(
        sessionId,
        { turnId, content: text, idempotencyKey },
        (event) => {
          if (event.event === 'delta') {
            const chunk = String(event.data.content ?? '')
            partial += chunk
            setMessages((previous) => appendToLastAssistant(previous, chunk))
          } else if (event.event === 'error') {
            streamError = new ApiError(
              200, String(event.data.code ?? 'STREAM_ERROR'),
              String(event.data.message ?? '回复中断。'),
            )
          } else if (event.event === 'done') {
            terminal = event.data
          }
        },
        controller.signal,
      )
      if (streamError) throw streamError
      const result = terminal?.response
      if (terminal?.incomplete || !result || typeof result !== 'object' ||
          !('reply' in result) || typeof result.reply !== 'string') {
        throw new ApiError(200, 'STREAM_INCOMPLETE', '回答未完成，请重试。')
      }
      const response = asSendMessageResponse(result as Record<string, unknown>)
      setMessages((previous) => replaceLastAssistant(previous, response.reply))
      setTicketFields(response.ticketFields ?? null)
      setTicketId(response.ticketId ?? null)
      setHandoffState(response.handoffState ?? 'none')
      setRequestId(response.gatewayRequestId ?? null)
      if (response.gatewayRequestId) onTrace?.(response.gatewayRequestId)
      setStatus('completed')
      turnRef.current = turnId
    } catch (reason) {
      const failure = streamError ?? reason
      const blocked = failure instanceof ApiError && failure.code === PAYMENT_CARD_CODE
      setInput(input)
      setMessages((previous) => {
        if (blocked || !partial) return previous.slice(0, -2)
        return [...previous.slice(0, -1), { role: 'assistant', content: partial, incomplete: true }]
      })
      if (controller.signal.aborted) {
        setStatus('cancelled')
      } else if (blocked) {
        setError('消息包含银行卡号。请删除银行卡号后重试。')
        setStatus('error')
      } else if (partial || streamError ||
          (failure instanceof ApiError && failure.code === 'STREAM_INCOMPLETE')) {
        setError('回答未完成，请重试。')
        setStatus('incomplete')
      } else {
        setError(failure instanceof Error ? `发送失败，请重试。${failure.message}` : '发送失败，请重试。')
        setStatus('error')
      }
    } finally {
      abortRef.current = null
      const active = document.activeElement
      if (!inputRef.current?.closest('[hidden]') &&
          (active === document.body || composerRef.current?.contains(active))) {
        inputRef.current?.focus()
      }
    }
  }

  function cancel() {
    abortRef.current?.abort()
  }

  async function handoff() {
    if (!sessionId || abortRef.current || handoffPendingRef.current || handoffActive) {
      return
    }
    handoffPendingRef.current = true
    setHandoffPending(true)
    setError(null)
    try {
      const response = await requestHandoff(
        sessionId,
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
    } finally {
      handoffPendingRef.current = false
      setHandoffPending(false)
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
          <span role="status" className={`status status-${status}`}>{statusText[status]}</span>
        </header>

        <div className="session-line">
          <span>session</span>
          <code>{sessionId ?? (status === 'sending' ? '创建中…' : '未连接')}</code>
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
              {message.incomplete && <span className="action-tag">未完成</span>}
              {message.action && <span className="action-tag">{message.action}</span>}
            </article>
          ))}
        </div>

        {ticketFields && <TicketCard key={ticketId} ticketId={ticketId} fields={ticketFields} />}

        {handoffState !== 'none' && (
          <p className="handoff">转人工状态：{handoffState}</p>
        )}
        {error && <p className="error" role="alert">{error}</p>}

        <div className="composer" ref={composerRef}>
          <textarea
            ref={inputRef}
            aria-label="客户消息"
            readOnly={status === 'streaming'}
            value={input}
            onChange={(event) => setInput(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.shiftKey &&
                  !event.nativeEvent.isComposing && event.keyCode !== 229) {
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
              disabled={!sessionId || handoffActive || handoffPending || status === 'streaming'}
            >
              {handoffPending ? '正在转接…' : '转人工'}
            </button>
            {status === 'streaming' ? (
              <button type="button" aria-label="停止生成" onClick={cancel}>
                停止
              </button>
            ) : (
              <button
                type="button"
                onClick={send}
                disabled={!sessionId || !input.trim() || handoffActive || handoffPending}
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
