import type { SseEvent } from '../types'

export async function* parseSse(response: Response): AsyncGenerator<SseEvent> {
  if (!response.body) {
    throw new Error('response has no body')
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) {
        break
      }
      buffer += decoder.decode(value, { stream: true })
      buffer = buffer.replace(/\r\n/g, '\n')
      let boundary = buffer.indexOf('\n\n')
      while (boundary >= 0) {
        const block = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        const event = parseBlock(block)
        if (event) {
          yield event
        }
        boundary = buffer.indexOf('\n\n')
      }
    }
    buffer += decoder.decode()
    const event = parseBlock(buffer.replace(/\r\n/g, '\n').replace(/\r/g, ''))
    if (event) {
      yield event
    }
  } finally {
    await reader.cancel().catch(() => undefined)
    reader.releaseLock()
  }
}

function parseBlock(block: string): SseEvent | null {
  let event = 'message'
  let data = ''
  for (const line of block.split('\n')) {
    if (line.startsWith('event:')) {
      event = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      data += (data ? '\n' : '') + line.slice(5).trim()
    }
  }
  if (!data) {
    return null
  }
  try {
    const payload = JSON.parse(data)
    if (payload && typeof payload === 'object' && !Array.isArray(payload)) {
      return { event, data: payload }
    }
  } catch {
    // Use the same public error for malformed JSON and non-object payloads.
  }
  return {
    event: 'error',
    data: { code: 'INVALID_SSE', message: '流式响应格式无效。' },
  }
}
