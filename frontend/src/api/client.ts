import type { SendMessageResponse, SseEvent, TicketView, Trace } from '../types'
import { parseSse } from './sse'

export class ApiError extends Error {
  status: number
  code: string

  constructor(status: number, code: string, message: string) {
    super(message)
    this.status = status
    this.code = code
  }
}

interface ApiEnvelope<T> {
  success: boolean
  code: string
  message: string
  data: T
}

export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, init)
  const body = (await response.json().catch(() => null)) as ApiEnvelope<T> | null
  if (!response.ok || !body?.success) {
    throw new ApiError(
      response.status,
      body?.code ?? 'REQUEST_FAILED',
      body?.message ?? `request failed (${response.status})`,
    )
  }
  return body.data
}

export function createSession(): Promise<{ sessionId: string; status: string }> {
  return request('/api/sessions', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: '{}',
  })
}

export function getTurn(sessionId: string, turnId: number): Promise<{
  status: 'NOT_FOUND' | 'PROCESSING' | 'FAILED' | 'COMPLETED'
  response: SendMessageResponse | null
  failureCode?: string | null
}> {
  return request(`/api/sessions/${encodeURIComponent(sessionId)}/turns/${turnId}`)
}

export function getTrace(requestId: string, signal?: AbortSignal): Promise<Trace> {
  return request(`/api/traces/${encodeURIComponent(requestId)}`, { signal })
}

export function confirmTicket(
  ticketId: string,
  idempotencyKey: string,
  fields: TicketView['fields'],
): Promise<TicketView> {
  return request(`/api/tickets/${encodeURIComponent(ticketId)}/confirm`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ idempotencyKey, fields }),
  })
}

export function cancelTicket(ticketId: string, idempotencyKey: string): Promise<TicketView> {
  return request(`/api/tickets/${encodeURIComponent(ticketId)}/cancel`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ idempotencyKey }),
  })
}

export function requestHandoff(
  sessionId: string,
  turnId: number,
  reason: string,
  idempotencyKey: string,
): Promise<{ sessionId: string; handoffState: string; ticketCount: number }> {
  return request(`/api/sessions/${encodeURIComponent(sessionId)}/handoff`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ turnId, reason, idempotencyKey }),
  })
}

export async function streamMessage(
  sessionId: string,
  body: { turnId: number; content: string; idempotencyKey: string },
  onEvent: (event: SseEvent) => void,
  signal?: AbortSignal,
): Promise<void> {
  const response = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/messages/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify(body),
    signal,
  })
  if (!response.ok) {
    const payload = (await response.json().catch(() => null)) as ApiEnvelope<unknown> | null
    throw new ApiError(
      response.status,
      payload?.code ?? 'STREAM_REQUEST_FAILED',
      payload?.message ?? `stream request failed (${response.status})`,
    )
  }
  for await (const event of parseSse(response)) {
    onEvent(event)
    if (event.event === 'done') {
      return
    }
  }

  signal?.throwIfAborted()
  throw new ApiError(response.status, 'STREAM_INCOMPLETE', '回复连接提前关闭，回答未完成。')
}

export function asSendMessageResponse(data: Record<string, unknown>): SendMessageResponse {
  return data as unknown as SendMessageResponse
}
