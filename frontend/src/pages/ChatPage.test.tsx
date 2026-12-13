// @vitest-environment happy-dom
import { act } from 'react'
import { expect, it, vi } from 'vitest'
import { button, element, ok, render, sse, type } from '../test/dom'
import { ChatPage } from './ChatPage'

function chatApi() {
  const fetcher = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetcher)
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', status: 'ACTIVE' }))
  return fetcher
}

const answer = (turnId: number) => new Response(sse('done', {
  response: { turnId, reply: '退款约三天到账。', handoffState: 'none' },
}))

it('reports a truncated reply, preserves partial text and allows another send', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(sse('delta', { content: '退款约' })))
  fetcher.mockResolvedValueOnce(ok({ status: 'FAILED', response: null }))
  fetcher.mockResolvedValueOnce(answer(1))
  await render(<ChatPage />)

  const input = element<HTMLTextAreaElement>('textarea')
  await type(input, '退款多久到账？')
  await act(() => button('发送').click())

  expect(element('[role="alert"]').textContent).toContain('回答未完成')
  expect(element('.messages').textContent).toContain('退款约')
  expect(button('发送').disabled).toBe(false)
  expect(document.activeElement).toBe(input)
  await act(() => button('发送').click())

  expect(element('.messages').textContent).toContain('退款约三天到账。')
  expect(document.querySelectorAll('.bubble-user')).toHaveLength(1)
  expect(JSON.parse(String(fetcher.mock.calls[3][1]?.body)).turnId).toBe(1)
})

it('restores blocked input and resends the edited message with the same turn ID', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(Response.json({
    success: false,
    code: 'guardrail_payment_card',
    message: 'blocked',
  }, { status: 422 }))
  fetcher.mockResolvedValueOnce(answer(1))
  fetcher.mockResolvedValueOnce(answer(2))
  await render(<ChatPage />)

  const input = element<HTMLTextAreaElement>('textarea')
  await type(input, '退款到测试银行卡')
  await act(() => button('发送').click())
  expect(element('[role="alert"]').textContent).toContain('请删除银行卡号后重试')
  expect(input.value).toBe('退款到测试银行卡')
  expect(element('.messages').textContent).not.toContain('退款到测试银行卡')
  expect(document.activeElement).toBe(input)

  await type(input, '退款到哪里？')
  await act(() => button('发送').click())
  await type(input, '要等几天？')
  await act(() => button('发送').click())
  expect(fetcher.mock.calls.slice(1).map(([, init]) => JSON.parse(String(init?.body))))
    .toMatchObject([
      { turnId: 1, content: '退款到测试银行卡' },
      { turnId: 1, content: '退款到哪里？' },
      { turnId: 2, content: '要等几天？' },
    ])
})

it('respects Shift+Enter and IME, then stops a request and restores composer focus', async () => {
  const fetcher = chatApi()
  fetcher.mockImplementationOnce((_, init) => new Promise((_, reject) => {
    init?.signal?.addEventListener('abort', () => reject(init.signal?.reason), { once: true })
  }))
  fetcher.mockResolvedValueOnce(ok({ status: 'FAILED', response: null }))
  await render(<ChatPage />)

  const input = element<HTMLTextAreaElement>('textarea')
  await type(input, '多行\n问题')
  const key = (options: KeyboardEventInit) => input.dispatchEvent(new KeyboardEvent(
    'keydown', { key: 'Enter', bubbles: true, cancelable: true, ...options },
  ))
  await act(() => {
    expect(key({ shiftKey: true })).toBe(true)
    expect(key({ isComposing: true })).toBe(true)
  })
  expect(fetcher).toHaveBeenCalledTimes(1)

  await act(() => { expect(key({})).toBe(false) })
  expect(fetcher).toHaveBeenCalledTimes(2)
  await act(() => button('停止生成').click())
  expect(fetcher.mock.calls[1][1]?.signal?.aborted).toBe(true)
  expect(button('发送').disabled).toBe(false)
  expect(document.activeElement).toBe(input)
})

const draftFields = { issue_type: 'refund', priority: 'normal', summary: '原摘要', order_id: 'FS20261212001', contact: null }
const ticketDraft = () => new Response(sse('done', {
  response: { turnId: 1, reply: '请确认草稿。', ticketId: 'ticket-1', ticketFields: draftFields },
}))

async function createDraft() {
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea[aria-label="客户消息"]'), '申请退款')
  await act(() => button('发送').click())
}

it('submits edits with confirmation and distinguishes them from server fields', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(ticketDraft())
  let finish!: (response: Response) => void
  fetcher.mockImplementationOnce(() => new Promise((resolve) => { finish = resolve }))
  await createDraft()

  const summary = element<HTMLTextAreaElement>('textarea[aria-label="摘要"]')
  await type(summary, '修正后的摘要')
  const confirm = button('确认草稿')
  await act(() => {
    confirm.click()
    confirm.click()
    button('取消草稿').click()
  })
  expect(fetcher).toHaveBeenCalledTimes(3)
  expect(fetcher.mock.calls[2][0]).toBe('/api/tickets/ticket-1/confirm')
  expect(JSON.parse(String(fetcher.mock.calls[2][1]?.body))).toMatchObject({
    idempotencyKey: expect.any(String),
    fields: { summary: '修正后的摘要' },
  })
  expect(button('确认草稿').disabled).toBe(true)
  expect(button('取消草稿').disabled).toBe(true)
  expect(summary.disabled).toBe(true)

  await act(() => finish(ok({ id: 'ticket-1', status: 'CONFIRMED', fields: draftFields })))
  expect(element('.ticket-card').textContent).toContain('已确认')
  expect(element('.ticket-card').textContent).toContain('修改未保存')
  expect(element('.ticket-card').textContent).toContain('原摘要')
})

it('reports a cancel failure, keeps draft changes and allows a single retry', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(ticketDraft())
  let fail!: (response: Response) => void
  fetcher.mockImplementationOnce(() => new Promise((resolve) => { fail = resolve }))
  fetcher.mockResolvedValueOnce(ok({ id: 'ticket-1', status: 'CANCELLED', fields: draftFields }))
  await createDraft()
  const summary = element<HTMLTextAreaElement>('textarea[aria-label="摘要"]')
  await type(summary, '保留这个修改')

  const cancel = button('取消草稿')
  await act(() => {
    cancel.click()
    cancel.click()
  })
  expect(element('.ticket-card').textContent).toContain('正在取消')
  expect(button('确认草稿').disabled).toBe(true)
  expect(fetcher).toHaveBeenCalledTimes(3)
  await act(() => fail(Response.json({ success: false, message: '服务暂时不可用' }, { status: 503 })))
  expect(element('.ticket-card [role="alert"]').textContent).toContain('取消失败')
  expect(summary.value).toBe('保留这个修改')
  await act(() => button('取消草稿').click())
  expect(fetcher.mock.calls[3][0]).toBe('/api/tickets/ticket-1/cancel')
  expect(fetcher.mock.calls[3][1]?.body).toBe(fetcher.mock.calls[2][1]?.body)
  expect(element('.ticket-card').textContent).toContain('已取消')
})

it('fills an editable example without sending it and retries session creation in place', async () => {
  const fetcher = vi.fn<typeof fetch>()
  vi.stubGlobal('fetch', fetcher)
  fetcher.mockRejectedValueOnce(new Error('服务暂不可用'))
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', status: 'ACTIVE' }))
  await render(<ChatPage />)
  await act(() => button('退款多久到账？').click())
  const input = element<HTMLTextAreaElement>('textarea[aria-label="客户消息"]')
  expect(input.value).toBe('退款多久到账？')
  expect(document.activeElement).toBe(input)
  expect(button('发送').disabled).toBe(true)
  await act(() => button('重新连接').click())
  expect(fetcher).toHaveBeenCalledTimes(2)
  expect(input.value).toBe('退款多久到账？')
  expect(button('发送').disabled).toBe(false)
})

it('uses ticket policy values, validates required edits and keeps the draft across an FAQ', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(ticketDraft()).mockResolvedValueOnce(answer(2))
  const edited = { ...draftFields, issue_type: 'invoice', priority: 'high', summary: '申请开票' }
  fetcher.mockResolvedValueOnce(ok({ id: 'ticket-1', status: 'CONFIRMED', fields: edited }))
  await createDraft()
  const issue = element<HTMLSelectElement>('select[aria-label="问题类型"]')
  const priority = element<HTMLSelectElement>('select[aria-label="优先级"]')
  expect(Array.from(issue.options, option => option.value).sort()).toEqual(['bug', 'invoice', 'refund', 'unresolved'])
  expect(Array.from(priority.options, option => option.value).sort()).toEqual(['high', 'normal'])
  await act(() => {
    issue.value = 'invoice'
    issue.dispatchEvent(new Event('change', { bubbles: true }))
    priority.value = 'high'
    priority.dispatchEvent(new Event('change', { bubbles: true }))
  })
  const summary = element<HTMLTextAreaElement>('textarea[aria-label="摘要"]')
  await type(summary, '   ')
  expect(button('确认草稿').disabled).toBe(true)
  expect(button('取消草稿').disabled).toBe(false)
  await type(summary, edited.summary)
  await type(element<HTMLTextAreaElement>('textarea[aria-label="客户消息"]'), '开票需要多久？')
  await act(() => button('发送').click())
  await act(() => button('确认草稿').click())
  expect(JSON.parse(String(fetcher.mock.calls[3][1]?.body)).fields).toEqual({
    issue_type: 'invoice', priority: 'high', summary: '申请开票',
  })
  expect(element('.ticket-card').textContent).toContain('申请开票')
  expect(element('.ticket-card').textContent).not.toContain('修改未保存')
})

it('leaves the reading position alone during streaming until the user returns to the bottom', async () => {
  const fetcher = chatApi()
  let stream!: ReadableStreamDefaultController<Uint8Array>
  fetcher.mockResolvedValueOnce(new Response(new ReadableStream({ start(controller) { stream = controller } })))
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea'), '查询退款')
  await act(() => button('发送').click())
  const log = element('.messages')
  Object.defineProperties(log, { scrollHeight: { value: 800 }, clientHeight: { value: 200 } })
  log.scrollTop = 100
  await act(() => { log.dispatchEvent(new Event('scroll')) })
  await act(() => stream.enqueue(new TextEncoder().encode(sse('delta', { content: '退款' }))))
  expect(log.textContent).toContain('退款')
  expect(log.scrollTop).toBe(100)
  await act(() => button('回到最新消息').click())
  expect(log.scrollTop).toBeGreaterThanOrEqual(600)
  await act(() => {
    stream.enqueue(new TextEncoder().encode(sse('done', { response: { reply: '退款已处理' } })))
    stream.close()
  })
})

it('marks handoff and disables further chat after connecting to the queue', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', handoffState: 'REQUESTED' }))
  await render(<ChatPage />)
  await act(() => button('转人工').click())
  expect(element<HTMLTextAreaElement>('textarea').disabled).toBe(true)
  expect(button('转人工').disabled).toBe(true)
  expect(element('.chat-panel').textContent).toContain('等待人工接入')
})

it('keeps a pending confirmation through FAQ and another ticket, keyed by ticket ID', async () => {
  const fetcher = chatApi()
  let finish!: (response: Response) => void
  fetcher.mockResolvedValueOnce(ticketDraft())
  fetcher.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  fetcher.mockResolvedValueOnce(answer(2))
  fetcher.mockResolvedValueOnce(new Response(sse('done', {
    response: { turnId: 3, reply: '新草稿', ticketId: 'ticket-2', ticketFields: { ...draftFields, summary: '第二张' } },
  })))
  await createDraft()
  const summary = element<HTMLTextAreaElement>('textarea[aria-label="摘要"]')
  await type(summary, '正在保存的修改')
  await act(() => button('确认草稿').click())
  for (const text of ['退款多久到账？', '另一个订单退款']) {
    await type(element<HTMLTextAreaElement>('textarea[aria-label="客户消息"]'), text)
    await act(() => button('发送').click())
    expect(summary.isConnected).toBe(true)
    expect(summary.value).toBe('正在保存的修改')
    expect(summary.disabled).toBe(true)
  }
  expect(document.querySelectorAll('.ticket-card')).toHaveLength(2)
  await act(() => finish(ok({ id: 'ticket-1', status: 'CONFIRMED', fields: { ...draftFields, summary: '正在保存的修改' } })))
  expect(element<HTMLTextAreaElement>('.ticket-card textarea').value).toBe('第二张')
  expect(element('.context').textContent).toContain('正在保存的修改')
  expect(element('.context').textContent).toContain('已确认')
})

it('omits null draft fields from the merge payload and checks Java string limits', async () => {
  const fetcher = chatApi()
  const fields = { ...draftFields, issue_type: 'bug', order_id: null }
  fetcher.mockResolvedValueOnce(new Response(sse('done', {
    response: { reply: '已创建', ticketId: 'ticket-bug', ticketFields: fields },
  })))
  fetcher.mockResolvedValueOnce(ok({ id: 'ticket-bug', status: 'CONFIRMED', fields }))
  await createDraft()
  const summary = element<HTMLTextAreaElement>('textarea[aria-label="摘要"]')
  expect(summary.maxLength).toBe(200)
  expect(element<HTMLInputElement>('input[aria-label="联系方式"]').maxLength).toBe(255)
  expect(element<HTMLInputElement>('input[aria-label="订单号"]').maxLength).toBe(64)
  await type(summary, '长'.repeat(201))
  expect(button('确认草稿').disabled).toBe(true)
  await type(summary, fields.summary)
  await act(() => button('确认草稿').click())
  expect(JSON.parse(String(fetcher.mock.calls[2][1]?.body)).fields).toEqual({})
})


it('keeps source snapshots attached to their answer and separates evidence from verification', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(sse('done', { response: {
    turnId: 1, reply: '可申请电子发票。', sources: [{ id: 'faq-invoice', title: '电子发票申请',
      version: 'demo-v1', content: '订单完成后，在订单详情页申请。' }],
  } })))
  fetcher.mockResolvedValueOnce(new Response(sse('done', { response: {
    turnId: 2, action: 'ANSWER', reply: '请向人工核实。', sources: [],
  } })))
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea'), '电子发票怎么申请？')
  await act(() => button('发送').click())
  expect(element('.faq-sources').textContent).toContain('生成时提供的知识库证据')
  expect(element('.faq-sources summary').textContent).toBe('电子发票申请')
  expect(element('.faq-sources').textContent).toContain('demo-v1')
  await type(element<HTMLTextAreaElement>('textarea'), '不在知识库的问题')
  await act(() => button('发送').click())
  expect(document.querySelectorAll('.faq-sources')).toHaveLength(2)
  expect(element('.messages').textContent).toContain('未检索到相关参考资料')
  expect(element('.faq-sources').textContent).toContain('faq-invoice')
})


it('recovers a committed local handoff after EOF and disables sending', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(''))
  fetcher.mockResolvedValueOnce(ok({ status: 'COMPLETED', response: {
    turnId: 1, action: 'HANDOFF', decisionReason: 'faq_no_evidence',
    reply: '仍未找到资料，已转人工。', handoffState: 'REQUESTED', sources: [],
  } }))
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea'), '不在知识库的问题')
  await act(() => button('发送').click())
  expect(fetcher.mock.calls[2][0]).toBe('/api/sessions/session-1/turns/1')
  expect(element<HTMLTextAreaElement>('textarea').disabled).toBe(true)
  expect(element('.messages').textContent).toContain('仍未找到资料，已转人工。')
  expect(element('.chat-panel').textContent).toContain('等待人工接入')
})

it('local clarification advances the turn and shows waiting for details', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(sse('done', { response: {
    turnId: 1, action: 'CLARIFY', decisionReason: 'faq_no_evidence', reply: '请补充具体产品。', sources: [], handoffState: 'none',
  } })))
  fetcher.mockResolvedValueOnce(answer(2))
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea'), '问题不明确')
  await act(() => button('发送').click())
  expect(element('.status').textContent).toBe('等待补充信息')
  expect(document.querySelector('.faq-sources')).toBeNull()
  await type(element<HTMLTextAreaElement>('textarea'), '退款多久到账？')
  await act(() => button('发送').click())
  expect(JSON.parse(String(fetcher.mock.calls[2][1]?.body)).turnId).toBe(2)
})


it('locks editing while a turn is processing and restores a committed clarification on sync', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(''))
  fetcher.mockResolvedValueOnce(ok({ status: 'PROCESSING', response: null }))
  fetcher.mockResolvedValueOnce(ok({ status: 'COMPLETED', response: {
    turnId: 1, action: 'CLARIFY', reply: '请补充产品名称。', handoffState: 'none', sources: [],
  } }))
  fetcher.mockResolvedValueOnce(answer(2))
  await render(<ChatPage />)
  const input = element<HTMLTextAreaElement>('textarea')
  await type(input, '不明确的问题')
  await act(() => button('发送').click())
  expect(input.readOnly).toBe(true)
  expect(button('发送').disabled).toBe(true)
  expect(button('转人工').disabled).toBe(true)
  await act(() => button('同步结果').click())
  expect(input.readOnly).toBe(false)
  expect(element('.status').textContent).toBe('等待补充信息')
  await type(input, '退款多久到账？')
  await act(() => button('发送').click())
  expect(JSON.parse(String(fetcher.mock.calls[4][1]?.body)).turnId).toBe(2)
})

it('recovers a committed handoff after cancellation instead of allowing an edited old turn', async () => {
  const fetcher = chatApi()
  fetcher.mockImplementationOnce((_, init) => new Promise((_, reject) => {
    init?.signal?.addEventListener('abort', () => reject(init.signal?.reason), { once: true })
  }))
  fetcher.mockResolvedValueOnce(ok({ status: 'COMPLETED', response: {
    turnId: 1, action: 'HANDOFF', reply: '已转人工。', handoffState: 'REQUESTED', sources: [],
  } }))
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea'), '补充的问题')
  await act(() => button('发送').click())
  await act(() => button('停止生成').click())
  expect(element<HTMLTextAreaElement>('textarea').disabled).toBe(true)
  expect(element('.messages').textContent).toContain('已转人工。')
})


it('restores editable input when the lost error is a committed payment-card rejection', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(''))
  fetcher.mockResolvedValueOnce(ok({ status: 'FAILED', response: null, failureCode: 'guardrail_payment_card' }))
  fetcher.mockResolvedValueOnce(answer(1))
  await render(<ChatPage />)
  const input = element<HTMLTextAreaElement>('textarea')
  await type(input, '退款多久到账 4111111111111111')
  await act(() => button('发送').click())
  expect(element('[role="alert"]').textContent).toContain('请删除银行卡号')
  await type(input, '退款多久到账')
  await act(() => button('发送').click())
  expect(JSON.parse(String(fetcher.mock.calls[3][1]?.body))).toMatchObject({ turnId: 1, content: '退款多久到账' })
  expect(document.querySelectorAll('.bubble-user')).toHaveLength(1)
  expect(element('.bubble-user').textContent).not.toContain('4111111111111111')
})

it('allows editing after an original-text retry returns a card rejection', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(''))
  fetcher.mockResolvedValueOnce(ok({ status: 'NOT_FOUND', response: null }))
  fetcher.mockResolvedValueOnce(Response.json({ success: false, code: 'guardrail_payment_card' }, { status: 422 }))
  fetcher.mockResolvedValueOnce(answer(1))
  await render(<ChatPage />)
  const input = element<HTMLTextAreaElement>('textarea')
  await type(input, '退款多久到账 4111111111111111')
  await act(() => button('发送').click())
  await act(() => button('发送').click())
  await type(input, '退款多久到账')
  await act(() => button('发送').click())
  expect(JSON.parse(String(fetcher.mock.calls[4][1]?.body))).toMatchObject({ turnId: 1, content: '退款多久到账' })
  expect(document.querySelectorAll('.bubble-user')).toHaveLength(1)
  expect(element('.bubble-user').textContent).not.toContain('4111111111111111')
})

it('retries an unknown processing turn with the original text without duplicating messages', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(''))
  fetcher.mockResolvedValueOnce(ok({ status: 'PROCESSING', response: null }))
  fetcher.mockResolvedValueOnce(answer(1))
  await render(<ChatPage />)
  await type(element<HTMLTextAreaElement>('textarea'), '退款多久到账')
  await act(() => button('发送').click())
  await act(() => button('按原文重试').click())
  expect(JSON.parse(String(fetcher.mock.calls[3][1]?.body))).toMatchObject({ turnId: 1, content: '退款多久到账' })
  expect(document.querySelectorAll('.bubble-user')).toHaveLength(1)
  expect(element('.messages').textContent).toContain('退款约三天到账。')
})

it('removes the previous provider link after a local handoff', async () => {
  const fetcher = chatApi()
  fetcher.mockResolvedValueOnce(new Response(sse('done', {
    response: { turnId: 1, reply: '退款约三天到账。', gatewayRequestId: 'req_previous' },
  })))
  fetcher.mockResolvedValueOnce(ok({ sessionId: 'session-1', handoffState: 'REQUESTED' }))
  await render(<ChatPage openTrace={vi.fn()} />)
  await type(element<HTMLTextAreaElement>('textarea'), '退款多久到账？')
  await act(() => button('发送').click())
  expect(button('查看本次调用')).toBeDefined()
  await act(() => button('转人工').click())
  expect(element('.session').textContent).not.toContain('查看本次调用')
  expect(element('.session').textContent).not.toContain('req_previous')
})
