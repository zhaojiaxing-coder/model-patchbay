import { afterEach, describe, expect, it, vi } from 'vitest'
import { streamMessage } from './client'

const body = { turnId: 1, content: '退款多久到账？', idempotencyKey: 'key-1' }

afterEach(() => vi.unstubAllGlobals())

describe('streamMessage', () => {
  it('rejects a clean EOF without done and delivers the partial answer', async () => {
    vi.stubGlobal('fetch', async () =>
      new Response('event: delta\ndata: {"content":"部分回复"}\n\n'),
    )
    const onEvent = vi.fn()

    await expect(streamMessage('session-1', body, onEvent)).rejects.toMatchObject({
      code: 'STREAM_INCOMPLETE',
    })
    expect(onEvent).toHaveBeenCalledWith({ event: 'delta', data: { content: '部分回复' } })
  })

  it('releases an open stream on done and ignores frames after it', async () => {
    const cancel = vi.fn()
    const stream = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(
          'event: done\ndata: {"incomplete":true}\n\n' +
          'event: delta\ndata: {"content":"迟到的增量"}\n\n',
        ))
      },
      cancel,
    })
    vi.stubGlobal('fetch', async () => new Response(stream))
    const onEvent = vi.fn()

    await streamMessage('session-1', body, onEvent)
    expect(onEvent.mock.calls).toEqual([[{ event: 'done', data: { incomplete: true } }]])
    expect(cancel).toHaveBeenCalledOnce()
    expect(stream.locked).toBe(false)
  })
})
