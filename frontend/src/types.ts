export type Action = 'ANSWER' | 'CLARIFY' | 'DRAFT_TICKET' | 'HANDOFF' | 'REFUSE'

export interface FaqSource {
  id: string
  title: string
  version: string
  content: string
}

export interface SendMessageResponse {
  sources?: FaqSource[]
  sessionId: string
  turnId: number
  decisionReason?: string | null
  action: Action
  reply: string
  sessionStatus: string
  ticketCount: number
  ticketId?: string | null
  ticketFields?: Record<string, unknown> | null
  handoffState: string
  businessTraceId?: string | null
  gatewayRequestId?: string | null
}

export interface Trace {
  request_id: string
  session_id?: string
  task?: string
  route_reason?: string
  provider?: string
  model?: string
  prompt_version?: string
  status: string
  total_cost: number
  currency: string
  latency_ms?: number
  created_at: string
}

export interface SseEvent {
  event: string
  data: Record<string, unknown>
}

export interface TicketView {
  id: string
  sessionId: string
  status: string
  fields: Record<string, unknown>
}
