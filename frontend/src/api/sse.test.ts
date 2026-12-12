import { describe, expect, it } from 'vitest'
import { parseSse } from './sse'

function responseFrom(chunks: (string | Uint8Array)[]): Response {
  const encoder = new TextEncoder()
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(typeof chunk === 'string' ? encoder.encode(chunk) : chunk)
      }
      controller.close()
    },
  })
  return new Response(stream, { headers: { 'Content-Type': 'text/event-stream' } })
}

async function collect(chunks: (string | Uint8Array)[]) {
  const events = []
  for await (const event of parseSse(responseFrom(chunks))) {
    events.push(event)
  }
  return events
}

describe('parseSse', () => {
  it('parses frames split across chunks with Chinese text', async () => {
    const events = await collect([
      'event: delta\ndata: {"content":"退款',
      '多久"}\n\nevent: delta\ndata: {"content":"到账？"}\n\n',
      'event: done\ndata: {"incomplete":false,"request_id":"req_1"}\n\n',
    ])

    expect(events).toHaveLength(3)
    expect(events[0]).toEqual({
      event: 'delta',
      data: { content: '退款多久' },
    })
    expect(events[1]).toEqual({
      event: 'delta',
      data: { content: '到账？' },
    })
    expect(events[2]).toEqual({
      event: 'done',
      data: { incomplete: false, request_id: 'req_1' },
    })
  })

  it('parses multiple frames in one chunk and CRLF', async () => {
    const events = await collect([
      'event: delta\r\ndata: {"content":"a"}\r\n\r\n',
      'event: error\r\ndata: {"code":"X","message":"bad"}\r\n\r\n',
    ])

    expect(events.map((event) => event.event)).toEqual(['delta', 'error'])
    expect(events[1].data).toEqual({ code: 'X', message: 'bad' })
  })
})

it('treats non-object data as an invalid frame instead of a successful done', async () => {
  expect(await collect(['event: done\ndata: null\n\n'])).toEqual([
    { event: 'error', data: { code: 'INVALID_SSE', message: '流式响应格式无效。' } },
  ])
})

it('decodes split UTF-8 bytes and accepts a complete frame without a final blank line', async () => {
  const bytes = new TextEncoder().encode('退款')
  expect(await collect([
    'event: delta\r\ndata: {"content":"',
    bytes.slice(0, 1),
    bytes.slice(1),
    '"}\r',
    '\n\r\nevent: done\r\ndata: {"incomplete":false}',
  ])).toEqual([
    { event: 'delta', data: { content: '退款' } },
    { event: 'done', data: { incomplete: false } },
  ])
})
