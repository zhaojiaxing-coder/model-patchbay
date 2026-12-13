import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import {
  ApiError,
  asSendMessageResponse,
  createSession,
  getTurn,
  requestHandoff,
  streamMessage,
} from '../api/client'
import { Icon } from '../components/Icon'
import { TicketCard } from '../components/TicketCard'
import type { FaqSource, SendMessageResponse } from '../types'
const examples = [
  { icon: 'refund', text: '退款多久到账？' },
  { icon: 'document', text: '如何申请电子发票？' },
  { icon: 'ticket', text: '订单 FS20261212001 申请退款' },
] as const

const statusText = {
  idle: '等待输入',
  sending: '正在创建会话',
  streaming: '正在回复',
  completed: '回复完成',
  clarifying: '等待补充信息',
  recovering: '正在确认结果',
  incomplete: '回复未完成',
  cancelled: '已停止回复',
  error: '请求失败',
}

type Status = keyof typeof statusText
const PAYMENT_CARD_CODE = 'guardrail_payment_card'

interface Message {
  role: 'user' | 'assistant'
  content: string
  incomplete?: boolean
  sources?: FaqSource[]
}

interface Ticket {
  id: string
  fields: Record<string, unknown>
}

export function ChatPage({ onTrace, openTrace, visible = true }: { openTrace?: (id: string) => void; onTrace?: (id: string) => void; visible?: boolean }) {
  const [sessionId, setSessionId] = useState<string | null>(null)
  const [messages, setMessages] = useState<Message[]>([])
  const [input, setInput] = useState('')
  const [status, setStatus] = useState<Status>('sending')
  const [error, setError] = useState<string | null>(null)
  const [tickets, setTickets] = useState<Ticket[]>([])
  const [attempt, setAttempt] = useState(0)
  const [following, setFollowing] = useState(true)
  const messagesRef = useRef<HTMLDivElement>(null)
  const contextRef = useRef<HTMLElement>(null)
  const [handoffState, setHandoffState] = useState('none')
  const [handoffPending, setHandoffPending] = useState(false)
  const handoffPendingRef = useRef(false)
  const [requestId, setRequestId] = useState<string | null>(null)

  const [uncertain, setUncertain] = useState<{ turnId: number; text: string } | null>(null)
  const retryText = useRef<string | null>(null)
  const reusePair = useRef(false)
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
        setError(`会话创建失败，请重新连接。${reason instanceof Error ? reason.message : ''}`)
        setStatus('error')
      })

    return () => {
      mounted = false
      abortRef.current?.abort()
    }
  }, [attempt])

  useLayoutEffect(() => {
    const log = messagesRef.current
    if (log && visible && following && messages.length) log.scrollTop = log.scrollHeight
  }, [messages, following, visible, error])

  function recordTrace(id: unknown) {
    if (typeof id !== 'string' || !id.trim()) return
    setRequestId(id.trim())
    onTrace?.(id.trim())
  }

  const handoffActive = handoffState !== 'none'

  function applyResponse(response: SendMessageResponse, turnId: number) {
    setMessages(previous => replaceLastAssistant(previous, response.reply).map((message, index, all) =>
      index === all.length - 1 ? { ...message, sources: response.action === 'ANSWER' || response.sources?.length
        ? response.sources ?? [] : undefined } : message))
    const { ticketId, ticketFields } = response
    if (ticketId && ticketFields) {
      setTickets(previous => previous.some(ticket => ticket.id === ticketId)
        ? previous : [{ id: ticketId, fields: ticketFields }, ...previous])
    }
    setHandoffState(response.handoffState ?? 'none')
    setRequestId(null)
    recordTrace(response.gatewayRequestId)
    setStatus(response.action === 'CLARIFY' ? 'clarifying' : 'completed')
    turnRef.current = turnId
    retryText.current = null
    reusePair.current = false
  }

  function showPaymentCardRejection() {
    retryText.current = null
    reusePair.current = false
    setUncertain(null)
    setMessages(previous => previous.slice(0, -2))
    setError('消息包含银行卡号。请删除银行卡号后重试。')
    setStatus('error')
  }

  async function recover(attempt: { turnId: number; text: string }) {
    setStatus('recovering')
    setUncertain(attempt)
    try {
      const state = await getTurn(sessionId!, attempt.turnId)
      if (state.status === 'COMPLETED' && state.response) {
        applyResponse(state.response, attempt.turnId)
        setInput('')
        setError(null)
        setUncertain(null)
        return true
      }
      if (state.status === 'FAILED' || state.status === 'NOT_FOUND') {
        if (state.failureCode === PAYMENT_CARD_CODE) {
          showPaymentCardRejection()
          return true
        }
        reusePair.current = true
        retryText.current = attempt.text
        setUncertain(null)
        setStatus('incomplete')
        setError('回答未完成，请按原文重试。')
      } else {
        setStatus('incomplete')
        setError('服务端仍在处理，请同步结果后继续。')
      }
    } catch {
      setStatus('incomplete')
      setError('暂时无法确认结果，请同步结果后继续。')
    }
    return false
  }

  async function send(retryUnknown?: { turnId: number; text: string }) {
    const text = retryUnknown?.text ?? input.trim()
    if (!text || !sessionId || abortRef.current || (uncertain && !retryUnknown) || handoffActive || handoffPendingRef.current) {
      return
    }
    if (retryText.current !== null && text !== retryText.current) {
      setInput(retryText.current)
      setError('上一轮尚未完成，已恢复原文，请重试。')
      return
    }
    const turnId = retryUnknown?.turnId ?? turnRef.current + 1
    const idempotencyKey = crypto.randomUUID()
    const controller = new AbortController()
    abortRef.current = controller
    setInput('')
    setUncertain(null)
    setError(null)
    setRequestId(null)
    setStatus('streaming')
    if (!retryUnknown && !reusePair.current) setMessages((previous) => [
      ...previous,
      { role: 'user', content: text },
      { role: 'assistant', content: '' },
    ])
    else setMessages(previous => replaceLastAssistant(previous, ''))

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
            recordTrace(event.data.gatewayRequestId)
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
      applyResponse(response, turnId)
    } catch (reason) {
      const failure = streamError ?? reason
      const blocked = failure instanceof ApiError && failure.code === PAYMENT_CARD_CODE
      setInput(text)
      if (blocked) {
        showPaymentCardRejection()
        return
      }
      if (controller.signal.aborted || !(failure instanceof ApiError) || failure.status === 200 || (retryUnknown && failure.status === 409)) {
        if (await recover({ turnId, text })) return
        // Keep the original pair for later reconciliation of an uncertain committed result.
        setMessages(previous => replaceLastAssistant(previous, partial || '回复未完成，等待确认结果。'))
        return
      }
      reusePair.current = false
      setMessages((previous) => {
        if (!partial) return previous.slice(0, -2)
        return [...previous.slice(0, -1), { role: 'assistant', content: partial, incomplete: true }]
      })
      if (controller.signal.aborted) {
        setStatus('cancelled')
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
        inputRef.current?.focus({ preventScroll: true })
      }
    }
  }

  function cancel() {
    abortRef.current?.abort()
  }

  async function handoff() {
    if (!sessionId || abortRef.current || uncertain || handoffPendingRef.current || handoffActive) {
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
      setRequestId(null)
      setHandoffState(response.handoffState)
      turnRef.current += 1
      setMessages((previous) => [
        ...previous,
        { role: 'assistant', content: '已为你转接人工客服，请稍候。' },
      ])
    } catch (reason) {
      setError('转人工失败，请稍后重试。' + (reason instanceof Error ? reason.message : ''))
    } finally {
      handoffPendingRef.current = false
      setHandoffPending(false)
    }
  }

  const handoffText = handoffState === 'CONNECTED' ? '人工已接入'
    : handoffState === 'ENDED' ? '人工服务已结束' : '等待人工接入'

  return (
    <section className="page">
      <header className="page-heading">
        <h1>客服会话</h1>
        <p>咨询常见问题，或提交需要跟进的订单和故障。</p>
      </header>
      <div className="chat-layout">
        <section className="panel chat-panel" aria-label="客服对话">
          <header className="panel-header">
            <div className="agent">
              <h2><Icon name="bot" size={21} />{handoffActive ? '人工客服' : '智能客服'}</h2>
              <span role="status" className={`status status-${handoffActive ? 'handoff' : status}`}>
                {handoffActive ? handoffText : statusText[status]}
              </span>
            </div>
            <button type="button" className="ghost" onClick={handoff}
              disabled={!sessionId || !!uncertain || handoffActive || handoffPending || status === 'streaming'}>
              <Icon name="headset" />{handoffPending ? '正在转接…' : '转人工'}
            </button>
          </header>
          <div className="transcript">
            <div className="messages" ref={messagesRef} role="log" aria-label="会话消息" tabIndex={0}
              onScroll={event => {
                const log = event.currentTarget
                setFollowing(log.scrollHeight - log.clientHeight - log.scrollTop <= 32)
              }}>
              {!messages.length && (
                <div className="welcome">
                  <span className="symbol"><Icon name="chat" size={26} /></span>
                  <h2>你好，有什么可以帮你？</h2>
                  <p className="muted">选择一个示例，编辑后发送。</p>
                  <div className="examples">
                    {examples.map(({ icon, text }) => (
                      <button key={text} type="button" className="ghost" onClick={() => {
                        setInput(text)
                        inputRef.current?.focus()
                      }}>
                        <Icon name={icon} />{text}<Icon name="fill" size={16} />
                      </button>
                    ))}
                  </div>
                </div>
              )}
              {messages.map((message, index) => (
                <article key={index} className={`bubble bubble-${message.role}`}>
                  <span>{message.role === 'user' ? '你' : '智能客服'}</span>
                  <p>{message.content || '正在生成回复…'}</p>
                  {message.role === 'assistant' && message.sources && (
                    <div className="faq-sources" aria-label="参考资料">
                      {message.sources.length ? <>
                        <span>参考资料 · 生成时提供的知识库证据</span>
                        {message.sources.map(source => (
                          <details key={source.id}>
                            <summary>{source.title}</summary>
                            <p>{source.content}</p>
                            <code>{source.id} · {source.version}</code>
                          </details>
                        ))}
                      </> : <span>未检索到相关参考资料，请核实回答中的政策信息。</span>}
                    </div>
                  )}
                  {message.incomplete && <span className="warning">回复未完成</span>}
                </article>
              ))}
            </div>
            {!following && messages.length > 0 && (
              <button type="button" className="ghost latest" onClick={() => setFollowing(true)}>
                <Icon name="down" size={16} />回到最新消息
              </button>
            )}
          </div>
          {tickets.length > 0 && (
            <button type="button" className="ghost jump-tickets" onClick={() => {
              const first = contextRef.current?.querySelector<HTMLElement>('.ticket-card')
              first?.focus({ preventScroll: true })
              first?.scrollIntoView({ block: 'start' })
            }}>
              <Icon name="ticket" />查看关联工单（{tickets.length}）
            </button>
          )}
          {error && (
            <div className="error" role="alert">
              <span>{error}</span>
              {uncertain && <button type="button" className="ghost" disabled={status === 'recovering'}
                onClick={() => void recover(uncertain)}>同步结果</button>}
              {uncertain && <button type="button" className="ghost" disabled={status === 'recovering'}
                onClick={() => void send(uncertain)}>按原文重试</button>}
              {!sessionId && <button type="button" className="ghost" onClick={() => {
                setStatus('sending')
                setError(null)
                setAttempt(value => value + 1)
              }}>重新连接</button>}
            </div>
          )}
          <div className="composer" ref={composerRef}>
            <textarea
              ref={inputRef}
              aria-label="客户消息"
              readOnly={status === 'streaming' || !!uncertain}
              value={input}
              onChange={(event) => setInput(event.target.value)}
              onKeyDown={(event) => {
                if (event.key === 'Enter' && !event.shiftKey &&
                    !event.nativeEvent.isComposing && event.keyCode !== 229) {
                  event.preventDefault()
                  void send()
                }
              }}
              placeholder={handoffActive ? handoffText : '输入客户问题…'}
              rows={2}
              disabled={handoffActive}
            />
            <div className="composer-actions">
              <span className="muted">{handoffActive ? handoffText : status === 'cancelled'
                ? '生成已停止，可编辑后重发。' : 'Enter 发送，Shift + Enter 换行'}</span>
              {status === 'streaming' ? (
                <button type="button" aria-label="停止生成" onClick={cancel}>
                  <Icon name="stop" />停止生成
                </button>
              ) : (
                <button
                  type="button"
                  onClick={() => void send()}
                  disabled={!sessionId || !!uncertain || !input.trim() || handoffActive || handoffPending}
                >
                  <Icon name="send" />发送
                </button>
              )}
            </div>
          </div>
        </section>
        <aside ref={contextRef} className="context" aria-label="当前会话信息">
          <section className="panel session">
            <h2>会话信息</h2>
            <dl className="summary">
              <div><dt>服务状态</dt><dd>{handoffActive ? handoffText : sessionId ? '智能客服接待中' : statusText[status]}</dd></div>
              <div><dt>关联工单</dt><dd>{tickets.length} 张</dd></div>
            </dl>
            {requestId && openTrace && <button className="ghost" onClick={() => openTrace(requestId)}>查看本次调用</button>}
            {!requestId && messages.length > 0 && ['completed','clarifying'].includes(status) &&
              <p className="muted">当前轮由业务规则处理，未调用模型。</p>}
            <details>
              <summary>技术详情</summary>
              <dl>
                <div><dt>会话 ID</dt><dd><code>{sessionId ?? '—'}</code></dd></div>
                <div><dt>最近的网关请求 ID</dt><dd><code>{requestId ?? '—'}</code></dd></div>
              </dl>
            </details>
          </section>
          {tickets.length === 0 ? (
            <section className="panel no-ticket">
              <h2><Icon name="ticket" />关联工单</h2>
              <p>暂无工单</p>
              <p className="muted">需要退款或开票时，请在消息中附上订单号。生成的草稿可在这里修改和确认。</p>
            </section>
          ) : tickets.map(ticket => (
            <TicketCard key={ticket.id} ticketId={ticket.id} fields={ticket.fields} />
          ))}
        </aside>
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
