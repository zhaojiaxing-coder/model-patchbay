import { useEffect, useState } from 'react'
import { Icon } from './components/Icon'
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
      <nav className="nav" aria-label="主导航">
        <span className="brand">
          <span className="brand-mark"><Icon name="patchbay" size={22} /></span>
          Model Patchbay
        </span>
        <div className="tabs">
          <button
            type="button"
            className="tab"
            aria-pressed={tab === 'chat'}
            onClick={() => setTab('chat')}
          >
            <Icon name="chat" />客服
          </button>
          <button
            type="button"
            className="tab"
            aria-pressed={tab === 'gateway'}
            onClick={() => setTab('gateway')}
          >
            <Icon name="activity" />网关面板
          </button>
        </div>
      </nav>
      <main>
        <div hidden={tab !== 'chat'}>
          <ChatPage openTrace={id => {
            setHistory(previous => rememberTrace(previous, id))
            setTab('gateway')
          }} visible={tab === 'chat'} onTrace={(id) => setHistory((previous) => rememberTrace(previous, id))} />
        </div>
        {tab === 'gateway' && <GatewayPage history={history} setHistory={setHistory} onChat={() => setTab('chat')} />}
      </main>
    </div>
  )
}
