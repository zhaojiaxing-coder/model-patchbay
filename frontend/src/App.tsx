import { useState } from 'react'
import { ChatPage } from './pages/ChatPage'
import { GatewayPage } from './pages/GatewayPage'
import './styles.css'

type Tab = 'chat' | 'gateway'

export default function App() {
  const [tab, setTab] = useState<Tab>('chat')

  return (
    <div className="app-shell">
      <nav className="nav">
        <span className="brand">Model Patchbay</span>
        <div className="tabs">
          <button
            type="button"
            className={tab === 'chat' ? 'tab active' : 'tab'}
            onClick={() => setTab('chat')}
          >
            客服
          </button>
          <button
            type="button"
            className={tab === 'gateway' ? 'tab active' : 'tab'}
            onClick={() => setTab('gateway')}
          >
            网关面板
          </button>
        </div>
      </nav>
      <main>
        <div hidden={tab !== 'chat'}>
          <ChatPage />
        </div>
        <div hidden={tab !== 'gateway'}>
          <GatewayPage active={tab === 'gateway'} />
        </div>
      </main>
    </div>
  )
}
