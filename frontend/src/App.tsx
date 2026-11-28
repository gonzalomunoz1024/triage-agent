import { AppHeader } from './components/AppHeader'
import { BridgePanel } from './components/BridgePanel'
import { ChecksPanel } from './components/ChecksPanel'
import { ClustersPanel } from './components/ClustersPanel'
import { ConnectCard } from './components/ConnectCard'
import { AgentSwitch, useAgent } from './components/AgentSwitch'
import { DevinWorkspace } from './components/devin/DevinWorkspace'
import { PromptComposer } from './components/PromptComposer'
import { RepositoriesPanel } from './components/RepositoriesPanel'
import { RunCard } from './components/RunCard'
import { useBridgeStatus } from './hooks/useBridgeStatus'
import { useChecks } from './hooks/useChecks'
import { useClusters } from './hooks/useClusters'
import { devinWaiting, useDevinSetup, useDevinTriages } from './hooks/useDevin'
import { useEffect } from 'react'
import { pendingApprovals, usePromptRuns } from './hooks/usePromptRuns'
import { useTheme } from './hooks/useTheme'
import { useToolsets } from './hooks/useToolsets'
import { useWorkspace } from './hooks/useWorkspace'

export default function App() {
  const { mode, cycle } = useTheme()
  const [agent, setAgent] = useAgent()
  const { status, unreachable } = useBridgeStatus()
  const { runs, send, cancel, decide } = usePromptRuns()
  const { checks, reset } = useChecks(status, runs)
  const backendReachable = status !== null
  // VS Code's tools change with the connected window, so the toolsets are read again when it does
  const vscodeTools = status?.environment.vscodeTools
  const bridgeKey = `${status?.connected}:${status?.windows}:${Array.isArray(vscodeTools) ? vscodeTools.length : 0}`
  const toolsets = useToolsets(backendReachable, bridgeKey)
  const { clusters, checking, refresh } = useClusters(backendReachable)
  // a prompt may have cloned or updated a repository, so the workspace is read again when one ends
  const finished = runs.filter((run) => run.state === 'done' || run.state === 'error').length
  const repos = useWorkspace(backendReachable, finished)

  const testMode = !!status?.testMode
  const ready = !!status?.connected && status.models.length > 0
  const active = runs.find((run) => run.state === 'sending' || run.state === 'streaming')

  // Devin triages keep going whichever agent is on screen, so they are followed here
  const devin = useDevinTriages(backendReachable)
  const devinSetup = useDevinSetup(backendReachable && agent === 'devin')
  const devinNeedsYou = devinWaiting(devin.triages)

  // a command, or Devin, can wait on the person for a long time: say so in the tab title
  const waiting = runs.reduce((count, run) => count + pendingApprovals(run).length, 0)
  useEffect(() => {
    document.title =
      waiting > 0
        ? `(${waiting}) Approval needed · Triage Agent`
        : devinNeedsYou > 0
          ? `(${devinNeedsYou}) Devin needs you · Triage Agent`
          : 'Triage Agent'
  }, [waiting, devinNeedsYou])

  // both agents use the same repositories and the same oc logins
  const repositories = (
    <RepositoriesPanel
      workspace={repos.workspace}
      task={repos.task}
      error={repos.error}
      last={repos.last}
      onAdd={repos.add}
      onUpdate={(name) => void repos.update(name)}
      onRefresh={() => void repos.refresh()}
      onDismiss={repos.dismiss}
    />
  )
  const clusterPanel = <ClustersPanel clusters={clusters} checking={checking} onRefresh={() => void refresh()} />

  return (
    <div className="min-h-screen bg-surface-secondary">
      <AppHeader
        status={status}
        unreachable={unreachable}
        themeMode={mode}
        onCycleTheme={cycle}
        devin={agent === 'devin' ? { status: devinSetup.status, checking: devinSetup.checking } : undefined}
      />

      <div className="mx-auto w-full max-w-6xl px-4 pt-6 sm:px-6">
        <AgentSwitch agent={agent} onChange={setAgent} badges={{ copilot: waiting, devin: devinNeedsYou }} />
      </div>

      {agent === 'devin' ? (
        <DevinWorkspace
          clusters={clusters}
          workspace={repos.workspace}
          devin={devin}
          setup={devinSetup}
          panels={
            <>
              {repositories}
              {clusterPanel}
            </>
          }
        />
      ) : (
      <main className="mx-auto grid w-full max-w-6xl grid-cols-[minmax(0,1fr)] gap-6 px-4 py-6 sm:px-6 lg:grid-cols-[minmax(0,1fr)_340px]">
        <div className="min-w-0 space-y-6">
          {!ready && <ConnectCard status={status} unreachable={unreachable} />}
          <PromptComposer
            status={status}
            toolsets={toolsets}
            busy={!!active}
            onSend={(request) => void send(request, testMode)}
            onStop={() => active && cancel(active)}
          />
          {runs.map((run) => (
            <RunCard key={run.key} run={run} onDecide={(callId, approve) => decide(run, callId, approve)} />
          ))}
        </div>

        <aside className="min-w-0 space-y-6">
          <ChecksPanel checks={checks} testMode={testMode} onReset={reset} />
          {repositories}
          {clusterPanel}
          <BridgePanel status={status} />
        </aside>
      </main>
      )}
    </div>
  )
}
