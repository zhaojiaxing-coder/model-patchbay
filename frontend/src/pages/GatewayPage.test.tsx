// @vitest-environment happy-dom
import { act } from 'react'
import { expect, it, vi } from 'vitest'
import App from '../App'
import { button, element, ok, render, sse, type } from '../test/dom'

const trace = (id: string) => ok({
  request_id: id,
  status: 'completed',
  route_reason: '选择便宜模型',
  total_cost: 0.000023,
  currency: 'CNY',
})

it('records chat and manual Trace IDs, reloads them and can remove them', async () => {
  const fetcher = vi.fn<typeof fetch>(async (url) => {
    if (url === '/api/sessions') return ok({ sessionId: 'session-1', status: 'ACTIVE' })
    if (url === '/api/sessions/session-1/messages/stream') {
      return new Response(sse('done', {
        response: { turnId: 1, reply: '已回复。', gatewayRequestId: 'req_chat' },
      }))
    }
    if (typeof url === 'string' && url.startsWith('/api/traces/')) return trace(url.split('/').at(-1)!)
    throw new Error(`意外请求 ${url}`)
  })
  vi.stubGlobal('fetch', fetcher)
  await render(<App />)
  await type(element<HTMLTextAreaElement>('textarea'), '查 Trace')
  await act(() => button('发送').click())
  await act(() => button('网关面板').click())
  expect(element('.trace-card').textContent).toContain('req_chat')

  await type(element<HTMLInputElement>('input[aria-label="请求 ID"]'), 'req_manual')
  await act(() => button('查询').click())
  expect(element('.trace-card').textContent).toContain('req_manual')
  expect(button('查询 Trace req_chat')).toBeDefined()
  expect(button('查询 Trace req_manual')).toBeDefined()

  await render(null)
  await render(<App />)
  await act(() => button('网关面板').click())
  expect(element('.trace-card').textContent).toContain('req_manual')
  await act(() => button('查询 Trace req_chat').click())
  expect(element('.trace-card').textContent).toContain('0.000023 CNY')
  expect(element('.trace-card').textContent).toContain('选择便宜模型')
  expect(element('.trace-card').textContent).not.toContain('0 ms')

  await act(() => button('删除历史 req_chat').click())
  await act(() => button('删除历史 req_manual').click())
  expect(element('.trace-history').textContent).toContain('暂无最近请求')
  await render(null)
  await render(<App />)
  await act(() => button('网关面板').click())
  expect(element('.trace-history').textContent).toContain('暂无最近请求')
})

it('shows query loading and failure, and ignores a superseded result', async () => {
  localStorage.setItem('lastGatewayRequestId', 'req_old')
  const fetcher = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetcher)
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', status: 'ACTIVE' }))
  let finishOld!: (response: Response) => void
  fetcher.mockImplementationOnce(() => new Promise((resolve) => { finishOld = resolve }))
  fetcher.mockResolvedValueOnce(Response.json({ success: false, message: '找不到请求' }, { status: 404 }))

  await render(<App />)
  await act(() => button('网关面板').click())
  expect(element('.gateway-panel [role="status"]').textContent).toContain('正在查询')
  await type(element<HTMLInputElement>('input[aria-label="请求 ID"]'), 'req_missing')
  await act(() => button('查询').click())
  expect(fetcher.mock.calls[1][1]?.signal?.aborted).toBe(true)
  await act(() => finishOld(trace('req_old')))
  expect(element('.gateway-panel [role="alert"]').textContent).toContain('找不到请求')
  expect(document.querySelector('.trace-card')).toBeNull()
  expect(document.querySelector('[aria-label="查询 Trace req_missing"]')).toBeNull()
})

it('preserves navigation focus if chat finishes while the user is in the gateway panel', async () => {
  const fetcher = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetcher)
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', status: 'ACTIVE' }))
  let finishReply!: (response: Response) => void
  fetcher.mockImplementationOnce(() => new Promise((resolve) => { finishReply = resolve }))
  await render(<App />)

  await type(element<HTMLTextAreaElement>('textarea'), '查看路由')
  await act(() => button('发送').click())
  await act(() => {
    const gatewayTab = button('网关面板')
    gatewayTab.focus()
    gatewayTab.click()
  })
  const search = element<HTMLInputElement>('input[aria-label="请求 ID"]')
  search.focus()
  await act(() => finishReply(new Response(sse('done', {
    response: { turnId: 1, reply: '已回复。', gatewayRequestId: 'req_async' },
  }))))

  expect(button('查询 Trace req_async')).toBeDefined()
  expect(document.activeElement).toBe(search)
  expect(document.querySelector('.trace-card')).toBeNull()
})

it('remembers the blocked SSE request ID only and shows its zero-cost Trace', async () => {
  const fetcher = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetcher)
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', status: 'ACTIVE' }))
  fetcher.mockResolvedValueOnce(new Response(
    sse('error', { code: 'guardrail_payment_card', gatewayRequestId: 'req_blocked' }) +
    sse('done', { incomplete: true }),
  ))
  fetcher.mockResolvedValueOnce(ok({
    request_id: 'req_blocked', status: 'guardrail_payment_card', total_cost: 0, latency_ms: 0, currency: 'CNY',
  }))
  await render(<App />)
  await type(element<HTMLTextAreaElement>('textarea'), '测试消息')
  await act(() => button('发送').click())
  expect(element('[role="alert"]').textContent).toContain('请删除银行卡号后重试')
  expect(JSON.parse(localStorage.getItem('gatewayRequestHistory')!)).toEqual(['req_blocked'])
  await act(() => button('网关面板').click())
  expect(fetcher.mock.calls[2][0]).toBe('/api/traces/req_blocked')
  expect(element('.trace-card').textContent).toContain('银行卡号拦截')
  expect(element('.trace-card').textContent).toContain('0.000000 CNY')
  expect(element('.trace-card').textContent).toContain('0 ms')
})

it('offers a path to chat and retries the failed ID even if the search text changed', async () => {
  const fetcher = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetcher)
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', status: 'ACTIVE' }))
  fetcher.mockRejectedValueOnce(new Error('暂不可用'))
  fetcher.mockResolvedValueOnce(trace('req_retry'))
  await render(<App />)
  await act(() => button('网关面板').click())
  await act(() => button('前往客服会话').click())
  expect(button('客服').getAttribute('aria-pressed')).toBe('true')
  await act(() => button('网关面板').click())
  const search = element<HTMLInputElement>('input[aria-label="请求 ID"]')
  await type(search, 'req_retry')
  await act(() => button('查询').click())
  await type(search, 'req_other')
  await act(() => button('重新查询').click())
  expect(fetcher.mock.calls[2][0]).toBe('/api/traces/req_retry')
  expect(element('.trace-card').textContent).toContain('req_retry')
})
