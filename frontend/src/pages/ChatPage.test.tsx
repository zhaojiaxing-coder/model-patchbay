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
  expect(JSON.parse(String(fetcher.mock.calls[2][1]?.body)).turnId).toBe(1)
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

const draftFields = { summary: '原摘要', order_id: 'FS20261212001', contact: null }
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

  const summary = element<HTMLInputElement>('input[aria-label="摘要"]')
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
    fields: { ...draftFields, summary: '修正后的摘要' },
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
  const summary = element<HTMLInputElement>('input[aria-label="摘要"]')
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
