import { useEffect, useState } from 'react'
import { ChatPage } from './pages/ChatPage'
import { GatewayPage } from './pages/GatewayPage'
import { readTraceHistory, rememberTrace, saveTraceHistory } from './traceHistory'
import './styles.css'

type Tab = 'chat' | 'gateway'

export default function App() {
  const [tab, setTab] = useState<Tab>('chat')
  const [history, setHistory] = useState(readTraceHistory)

  useEffect(() => saveTraceHistory(history), [history])

  return (
    <div className="app-shell">
      <nav className="nav">
        <span className="brand">Model Patchbay</span>
        <div className="tabs">
          <button
            type="button"
            className={tab === 'chat' ? 'tab active' : 'tab'}
            aria-pressed={tab === 'chat'}
            onClick={() => setTab('chat')}
          >
            客服
          </button>
          <button
            type="button"
            className={tab === 'gateway' ? 'tab active' : 'tab'}
            aria-pressed={tab === 'gateway'}
            onClick={() => setTab('gateway')}
          >
            网关面板
          </button>
        </div>
      </nav>
      <main>
        <div hidden={tab !== 'chat'}>
          <ChatPage onTrace={(id) => setHistory((previous) => rememberTrace(previous, id))} />
        </div>
        {tab === 'gateway' && <GatewayPage history={history} setHistory={setHistory} />}
      </main>
    </div>
  )
}
