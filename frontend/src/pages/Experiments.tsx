import { useEffect, useState } from 'react'
import { request } from '../api/client'
import simulation from '../../../docs/evidence/routing.json'

type Config = { dataset: string; split: string; profile?: string; [key: string]: unknown }
type Job = {
  jobId: string
  runId: string
  type: string
  status: string
  createdAt: string
  updatedAt: string
  claimNo: number
  errorCode: string | null
  progress: { turns?: number }
  config: Config
  comparisonKey: string
  requestId?: string
}
type Report = {
  provider_mode: string
  quality_gate: string
  n_turns: number
  n_conversations: number
  unknown_turns: number
  known_micros: number | null
  reserved_micros: number | null
  cost_complete: boolean
  accuracy: number
  latency_p95_ms: number | null
  observations: {
    conversation: string
    turn: number
    expected?: string
    action: string
    reason?: string
    request?: string
    micros?: number
  }[]
}
const names: Record<string, string> = {
  rule: '静态',
  all_cheap: '全便宜',
  all_strong: '全强',
  multi_signal: '多信号',
  keyword: '关键词',
  context: '上下文长度',
  history: '历史风险',
  no_keyword: '去掉关键词',
  no_history: '去掉历史',
  no_context: '去掉长度',
  business_replay: '业务回放',
  QUEUED: '排队中',
  RUNNING: '运行中',
  SUCCEEDED: '执行成功',
  FAILED: '执行失败',
  RETRY_WAIT: '等待重试',
  CANCEL_REQUESTED: '正在取消',
  CANCELLED: '已取消',
  BLOCKED_RECONCILIATION: '等待对账',
  pass: '业务回归通过',
  fail: '业务回归未通过',
  unavailable: '质量不可判定',
}
const active = (job: Job) => ['QUEUED', 'RUNNING', 'RETRY_WAIT', 'CANCEL_REQUESTED'].includes(job.status)
const title = (job: Job) => names[job.config.profile ?? job.type] ?? job.type
const post = (value: unknown) => ({
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(value),
})
const message = (e: unknown) => (e instanceof Error ? e.message : '服务暂不可用')
const endpoint = '/api/evaluations'
const reportUrl = (id: string) => endpoint + '/' + id + '/report'

export function Experiments({ open }: { open: (id: string) => void }) {
  const [jobs, setJobs] = useState<Job[] | null>(null)
  const [id, select] = useState(() => sessionStorage.getItem('selectedEvaluation') ?? '')
  const [compare, setCompare] = useState('')
  const [report, setReport] = useState<Report>()
  const [baseline, setBaseline] = useState<Report>()
  const [problem, fail] = useState('')
  const [reload, load] = useState(0)
  const [sending, send] = useState(false)
  const [profile, choose] = useState('rule')
  const [submission, setSubmission] = useState<{ key: string; body: string }>()
  const current = jobs?.find((j) => j.jobId === id) ?? jobs?.[0]
  const selected = current?.jobId
  const state = current?.status
  useEffect(() => {
    if (id) sessionStorage.setItem('selectedEvaluation', id)
  }, [id])
  const other = jobs?.find(
    (j) => j.jobId === compare && j.jobId !== selected && j.comparisonKey === current?.comparisonKey,
  )
  useEffect(() => {
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    async function list() {
      try {
        const rows = await request<Job[]>(endpoint, { signal: controller.signal })
        if (controller.signal.aborted) return
        if (id && !rows.some((row) => row.jobId === id)) {
          try {
            const saved = await request<Job>(endpoint + '/' + encodeURIComponent(id), {
              signal: controller.signal,
            })
            rows.unshift(saved)
          } catch (e) {
            if (controller.signal.aborted) return
            fail('所选任务暂不可用，请刷新重试。' + message(e))
          }
        }
        setJobs(rows)
        if (rows.some(active)) timer = setTimeout(list, 1800)
      } catch (e) {
        if (!controller.signal.aborted) fail(message(e))
      }
    }
    void list()
    return () => {
      controller.abort()
      clearTimeout(timer)
    }
  }, [reload, id])
  useEffect(() => {
    setReport(undefined)
    setBaseline(undefined)
    if (!selected || state !== 'SUCCEEDED') return
    const controller = new AbortController()
    const read = (job: string) => request<Report>(reportUrl(job), { signal: controller.signal })
    Promise.all([read(selected), other && read(other.jobId)])
      .then(([a, b]) => {
        if (!controller.signal.aborted) {
          setReport(a)
          setBaseline(b)
        }
      })
      .catch((e) => {
        if (!controller.signal.aborted) fail(message(e))
      })
    return () => controller.abort()
  }, [selected, state, other?.jobId, reload])
  function refresh() {
    fail('')
    load((n) => n + 1)
  }
  async function start(copy?: Job) {
    const kind = copy?.type ?? (profile === 'business_replay' ? profile : 'gateway_compare')
    const config =
      (copy && Object.fromEntries(Object.entries(copy.config).filter(([k]) => k !== 'knowledge'))) ??
      (kind === 'business_replay'
        ? { dataset: 'business_contracts', split: 'all', strict: true }
        : { dataset: 'seed', split: 'dev', profile })
    const body = JSON.stringify({ type: kind, config })
    const key = submission?.body === body ? submission.key : crypto.randomUUID()
    setSubmission({ key, body })
    send(true)
    try {
      const j = await request<Job>(endpoint, post({ type: kind, config, idempotencyKey: key }))
      setSubmission(undefined)
      select(j.jobId)
      setCompare('')
      refresh()
    } catch (e) {
      fail(message(e))
    } finally {
      send(false)
    }
  }
  async function cancel(job: Job) {
    send(true)
    try {
      await request(endpoint + '/' + job.jobId + '/cancel', post({}))
      refresh()
    } catch (e) {
      fail(message(e))
    } finally {
      send(false)
    }
  }
  return (
    <section className="panel lab">
      <div className="lab-tools">
        <select aria-label="实验配置" value={profile} onChange={(e) => choose(e.target.value)}>
          {['business_replay', ...Object.keys(simulation.summary)].map((k) => (
            <option key={k} value={k}>
              {names[k]} · {k === 'business_replay' ? '契约集' : '开发集'}
            </option>
          ))}
        </select>
        <button disabled={sending} onClick={() => void start()}>
          新建评测
        </button>
        <button className="ghost" onClick={refresh}>
          刷新
        </button>
      </div>
      <p className="muted">每次新建都会生成独立运行 ID，使用服务端配置的模型和预算。</p>
      {problem && (
        <p role="alert" className="error">
          {problem}
        </p>
      )}
      {!jobs && !problem && <p role="status">正在读取任务…</p>}
      {jobs?.length === 0 && <p className="empty">暂无运行记录，选择配置后可新建评测。</p>}
      {jobs && current && (
        <div className="job-grid">
          <aside>
            <h2>最近运行</h2>
            {jobs.map((j) => (
              <button
                key={j.jobId}
                aria-pressed={j.jobId === selected}
                onClick={() => {
                  select(j.jobId)
                  setCompare('')
                }}
              >
                <b>
                  {title(j)} · {names[j.status] ?? j.status}
                </b>
                <small>
                  {j.runId.slice(0, 8)} · {j.progress.turns ?? 0} 轮 ·{' '}
                  {new Date(j.createdAt).toLocaleString()}
                </small>
              </button>
            ))}
          </aside>
          <article key={selected}>
            <h2>
              {title(current)} <span className="badge">{names[current.status] ?? current.status}</span>
            </h2>
            <p>
              {current.config.dataset} / {current.config.split} · 领取 {current.claimNo} 次 · 已处理{' '}
              {current.progress.turns ?? 0} 轮 · {active(current) ? '截至上次更新' : '总耗时'}{' '}
              {((Date.parse(current.updatedAt) - Date.parse(current.createdAt)) / 1000).toFixed(1)} 秒
            </p>
            <details>
              <summary>运行标识与配置</summary>
              <p>
                任务 <code>{current.jobId}</code>
              </p>
              <p>
                运行 <code>{current.runId}</code>
              </p>
              <code>{JSON.stringify(current.config)}</code>
              <button className="ghost" onClick={() => void navigator.clipboard.writeText(current.runId)}>
                复制运行 ID
              </button>
            </details>
            {current.errorCode && <p className="warning">{current.errorCode}</p>}
            {current.requestId && (
              <button className="ghost" onClick={() => open(current.requestId!)}>
                查看关联请求
              </button>
            )}
            {active(current) ? (
              <button
                className="ghost"
                disabled={sending || state === 'CANCEL_REQUESTED'}
                onClick={() => void cancel(current)}
              >
                取消任务
              </button>
            ) : (
              <button className="ghost" disabled={sending} onClick={() => void start(current)}>
                复用配置新建
              </button>
            )}
            {report && state === 'SUCCEEDED' && (
              <>
                <p>
                  {report.provider_mode === 'fake' ? '模拟运行' : '服务端模型'} · {names[report.quality_gate]}{' '}
                  · {report.n_conversations} 段 / {report.n_turns} 轮
                </p>
                <dl className="metrics">
                  <div>
                    <dt>已知费用 · 微元</dt>
                    <dd>{report.known_micros ?? '未知'}</dd>
                  </div>
                  <div>
                    <dt>费用覆盖</dt>
                    <dd>
                      {report.n_turns - report.unknown_turns} / {report.n_turns}
                    </dd>
                  </div>
                  <div>
                    <dt>逐轮执行 P95</dt>
                    <dd>
                      {report.latency_p95_ms == null
                        ? '不可用'
                        : report.latency_p95_ms === 0
                          ? '小于 1 ms'
                          : report.latency_p95_ms + ' ms'}
                    </dd>
                  </div>
                </dl>
                {!report.cost_complete && (
                  <p className="warning">部分用量未知，已知费用仅覆盖可核对的轮次。</p>
                )}
                <select
                  aria-label="选择基线"
                  value={other?.jobId ?? ''}
                  onChange={(e) => setCompare(e.target.value)}
                >
                  <option value="">对比同一数据、预算和环境的运行</option>
                  {jobs
                    .filter(
                      (j) =>
                        j.jobId !== selected &&
                        j.comparisonKey === current.comparisonKey &&
                        j.status === 'SUCCEEDED',
                    )
                    .map((j) => (
                      <option key={j.jobId} value={j.jobId}>
                        {title(j)} · {j.runId.slice(0, 8)}
                      </option>
                    ))}
                </select>
                {baseline && (
                  <p>
                    {[report, baseline].every(
                      (r) => r.cost_complete && r.known_micros != null && r.reserved_micros === 0,
                    ) &&
                    report.n_turns === baseline.n_turns &&
                    report.provider_mode === baseline.provider_mode
                      ? '相对基线费用差 ' +
                        (report.known_micros! - baseline.known_micros!) +
                        ' 微元，仅供成本核对'
                      : '用量或执行覆盖不一致，无法比较费用'}
                  </p>
                )}
                <h2>逐轮核对</h2>
                {report.observations.map((r) => (
                  <details key={r.conversation + '-' + r.turn}>
                    <summary>
                      {r.expected && r.expected !== r.action ? '⚠ 动作不符 · ' : ''}
                      {r.conversation} / {r.turn} · {r.action} · {r.micros ?? '未知'} 微元
                    </summary>
                    <p>
                      {r.reason} {r.expected && '预期 ' + r.expected}
                    </p>
                    {r.request ? (
                      <button onClick={() => open(r.request!)}>查看调用</button>
                    ) : (
                      <span>业务本地处理</span>
                    )}
                  </details>
                ))}
              </>
            )}
          </article>
        </div>
      )}
    </section>
  )
}

type Hit = { id: string; title: string; rank: number; version: string; score: number }
const channels = { keyword: '关键词', lucene: '全文', vector: '向量', hybrid: '融合' }
type Channel = keyof typeof channels
type Result = Record<Channel, Hit[]> & { version: string; degraded: boolean; micros: Record<string, number> }

export function Retrieval() {
  const [query, set] = useState('人工客服周日上班不')
  const [result, show] = useState<Result>()
  const [busy, wait] = useState(false)
  const [problem, fail] = useState('')
  async function search() {
    wait(true)
    show(undefined)
    fail('')
    try {
      show(await request<Result>('/api/knowledge/compare', post({ text: query.trim() })))
    } catch (e) {
      fail('检索暂不可用，请确认已启用并发布知识库。' + message(e))
    } finally {
      wait(false)
    }
  }
  return (
    <section className="panel lab">
      <h2>同版本检索对比</h2>
      <p className="muted">每路最多显示 3 条候选。向量相似度低于 0.65 的候选不参与融合。</p>
      <form
        className="lab-tools"
        onSubmit={(e) => {
          e.preventDefault()
          void search()
        }}
      >
        <input
          aria-label="检索问题"
          maxLength={512}
          disabled={busy}
          value={query}
          onChange={(e) => {
            set(e.target.value)
            show(undefined)
          }}
        />
        <button disabled={!query.trim() || busy}>{busy ? '检索中…' : '对比检索'}</button>
      </form>
      {problem && (
        <p className="error" role="alert">
          {problem}
        </p>
      )}
      {result && (
        <>
          <p className="muted">
            知识库版本 <code>{result.version}</code> · 嵌入 {result.micros.embedding} μs
          </p>
          {result.degraded && <p className="warning">向量服务降级，融合仅使用当前版本的全文结果。</p>}
          <div className="channels">
            {(Object.keys(channels) as Channel[]).map((k) => (
              <section key={k}>
                <h2>
                  {channels[k]} <small>{result.micros[k === 'hybrid' ? 'fusion' : k]} μs</small>
                </h2>
                {!result[k].length && (
                  <p className="muted">{result.degraded && k === 'vector' ? '不可用' : '无命中'}</p>
                )}
                {result[k].map((h) => (
                  <details key={h.id}>
                    <summary>
                      {h.rank}. {h.title}
                    </summary>
                    <code>
                      {h.id} · {h.version}
                    </code>
                    <p>
                      得分 {h.score.toFixed(4)} {k === 'vector' && h.score < 0.65 && '· 低于门限'}
                    </p>
                  </details>
                ))}
              </section>
            ))}
          </div>
          <p className="muted">显示各阶段独立耗时。各路得分口径不同，只比较排序。</p>
        </>
      )}
    </section>
  )
}

export function Strategy() {
  const groups = Object.entries(simulation.summary)
  const maximum = Math.max(...groups.map(([, s]) => s.mean_micros))
  return (
    <section className="panel lab">
      <h2>
        路由成本对照 <span className="badge">模拟 · 探索性</span>
      </h2>
      <p>
        冻结留出集 · {simulation.conversations} 段对话，每次 {simulation.planned_turns} 轮，每组 3
        次独立运行。
      </p>
      <p className="warning">
        FakeProvider 无法判定回答质量，保留静态策略。区间按会话重采样，正值表示比静态策略少花费。
      </p>
      <table className="strategy">
        <thead>
          <tr>
            <th>策略</th>
            <th>平均费用 · 微元</th>
            <th>强模型次数</th>
            <th>
              每段费用减少量
              <br />
              95% 区间
            </th>
          </tr>
        </thead>
        <tbody>
          {groups.map(([name, s]) => (
            <tr key={name}>
              <th>{names[name]}</th>
              <td>
                <div className="bar">
                  <i style={{ width: (s.mean_micros / maximum) * 100 + '%' }} />
                </div>
                {s.mean_micros}
              </td>
              <td>{s.strong_calls}</td>
              <td>{s.paired_interval95.join(' 至 ')}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <details>
        <summary>运行与动作不符样本</summary>
        {Object.entries(simulation.runs).map(([key, runs]) => (
          <details key={key}>
            <summary>{names[key]}</summary>
            {runs.map((r) => (
              <p key={r.run}>
                <code>{r.run}</code> · {r.executed} 轮 · {r.mismatches.join('、') || '无动作不符'}
              </p>
            ))}
          </details>
        ))}
      </details>
    </section>
  )
}
