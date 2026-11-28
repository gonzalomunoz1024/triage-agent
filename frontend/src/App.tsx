import { AppHeader } from './components/AppHeader'
import { BridgePanel } from './components/BridgePanel'
import { ChecksPanel } from './components/ChecksPanel'
import { ClustersPanel } from './components/ClustersPanel'
import { ConnectCard } from './components/ConnectCard'
import { PromptComposer } from './components/PromptComposer'
import { RunCard } from './components/RunCard'
import { useBridgeStatus } from './hooks/useBridgeStatus'
import { useChecks } from './hooks/useChecks'
import { useClusters } from './hooks/useClusters'
import { usePromptRuns } from './hooks/usePromptRuns'
import { useTheme } from './hooks/useTheme'
import { useToolsets } from './hooks/useToolsets'

export default function App() {
  const { mode, cycle } = useTheme()
  const { status, unreachable } = useBridgeStatus()
  const { runs, send, cancel } = usePromptRuns()
  const { checks, reset } = useChecks(status, runs)
  const backendReachable = status !== null
  const toolsets = useToolsets(backendReachable)
  const { clusters, checking, refresh } = useClusters(backendReachable)

  const testMode = !!status?.testMode
  const ready = !!status?.connected && status.models.length > 0
  const active = runs.find((run) => run.state === 'sending' || run.state === 'streaming')

  return (
    <div className="min-h-screen bg-surface-secondary">
      <AppHeader status={status} unreachable={unreachable} themeMode={mode} onCycleTheme={cycle} />

      <main className="mx-auto grid w-full max-w-6xl gap-6 px-4 py-6 sm:px-6 lg:grid-cols-[minmax(0,1fr)_340px]">
        <div className="min-w-0 space-y-6">
          {!ready && <ConnectCard status={status} unreachable={unreachable} />}
          <PromptComposer
            status={status}
            toolsets={toolsets}
            clusters={clusters}
            busy={!!active}
            onSend={(request) => void send(request, testMode)}
            onStop={() => active && cancel(active)}
          />
          {runs.map((run) => (
            <RunCard key={run.key} run={run} />
          ))}
        </div>

        <aside className="space-y-6">
          <ChecksPanel checks={checks} testMode={testMode} onReset={reset} />
          <ClustersPanel clusters={clusters} checking={checking} onRefresh={() => void refresh()} />
          <BridgePanel status={status} />
        </aside>
      </main>
    </div>
  )
}
