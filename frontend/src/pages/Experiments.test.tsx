// @vitest-environment happy-dom
import { act } from 'react'
import { expect, it, vi } from 'vitest'
import { button, element, ok, render } from '../test/dom'
import { Experiments, Retrieval } from './Experiments'

const job = {
  jobId: 'job1',
  runId: 'run1',
  status: 'SUCCEEDED',
  progress: { turns: 1 },
  claimNo: 1,
  config: { profile: 'rule', dataset: 'seed', split: 'dev' },
  comparisonKey: 'A',
  createdAt: '2026-12-13T00:00:00Z',
  updatedAt: '2026-12-13T00:00:06Z',
}
const report = {
  n_turns: 1,
  n_conversations: 1,
  unknown_turns: 1,
  known_micros: null,
  provider_mode: 'fake',
  quality_gate: 'unavailable',
  cost_complete: false,
  observations: [{ conversation: 'faq', turn: 1, action: 'AI_RESOLVED', request: 'req_1' }],
}

it('keeps unknown costs and missing latency distinct from zero and filters incompatible runs', async () => {
  sessionStorage.clear()
  const open = vi.fn()
  vi.stubGlobal(
    'fetch',
    vi.fn(async (path: string) =>
      path.endsWith('/report') ? ok(report) : ok([job, { ...job, jobId: 'job2', comparisonKey: 'B' }]),
    ),
  )
  await render(<Experiments open={open} />)
  expect(element('article').textContent).toContain('模拟运行')
  expect(element('article').textContent).toContain('6.0 秒')
  expect([...element('.metrics').querySelectorAll('dd')].map((x) => x.textContent)).toEqual([
    '未知',
    '0 / 1',
    '不可用',
  ])
  expect(element<HTMLSelectElement>('select[aria-label="选择基线"]').options.length).toEqual(1)
  await act(() => button('查看调用').click())
  expect(open).toHaveBeenCalledWith('req_1')
})

it('reuses the submission key after a lost response, then rotates it for a new experiment', async () => {
  sessionStorage.clear()
  const keys: string[] = []
  vi.stubGlobal(
    'fetch',
    vi.fn(async (path: string, init?: RequestInit) => {
      if (init?.method === 'POST') {
        keys.push(JSON.parse(String(init.body)).idempotencyKey)
        if (keys.length === 1) throw Error('连接中断')
        return ok(job)
      }
      return path.endsWith("/report") ? ok(report) : ok([job])
    }),
  )
  await render(<Experiments open={vi.fn()} />)
  for (let i = 0; i < 3; i++) await act(() => button('新建评测').click())
  expect(keys[0]).toBeTruthy()
  expect(keys[0]).toEqual(keys[1])
  expect(keys[1]).not.toEqual(keys[2])
  sessionStorage.clear()
})

it('distinguishes a degraded vector channel from an empty result', async () => {
  vi.stubGlobal(
    'fetch',
    vi.fn(async () =>
      ok({ version: 'v1', keyword: [], lucene: [], vector: [], hybrid: [], degraded: true, micros: {} }),
    ),
  )
  await render(<Retrieval />)
  await act(() => button('对比检索').click())
  expect(element('.channels').textContent).toContain('不可用')
  expect(element('.channels').textContent).toContain('无命中')
})
