import { useCallback, useEffect, useMemo } from 'react'
import { AgentSwitch, useAgent } from './components/AgentSwitch'
import { AppHeader } from './components/AppHeader'
import { BridgePanel } from './components/BridgePanel'
import { ChecksPanel } from './components/ChecksPanel'
import { ClustersPanel } from './components/ClustersPanel'
import { ConnectCard } from './components/ConnectCard'
import { PromptComposer } from './components/PromptComposer'
import { RepositoriesPanel } from './components/RepositoriesPanel'
import { SessionList } from './components/SessionList'
import { SessionView } from './components/SessionView'
import { useBridgeStatus } from './hooks/useBridgeStatus'
import { useChecks } from './hooks/useChecks'
import { useClusters } from './hooks/useClusters'
import { useSessions } from './hooks/useSessions'
import { useTheme } from './hooks/useTheme'
import { useToolsets } from './hooks/useToolsets'
import { useWorkspace } from './hooks/useWorkspace'
import { guideFor } from './lib/agents'
import { api } from './lib/api'
import { isLive, pendingApprovals, pendingQuestions } from './lib/runs'

export default function App() {
  const { mode, cycle } = useTheme()
  const { status, unreachable } = useBridgeStatus()
  const { sessions, current, open, send, cancel, decide, answer } = useSessions()
  const runs = useMemo(() => sessions.flatMap((session) => session.runs), [sessions])
  // the agents come from the backend, so a new one shows up here without a change to the page
  const [agentId, setAgent] = useAgent()
  const agents = status?.agents ?? []
  const agent = agents.find((candidate) => candidate.id === agentId) ?? agents[0]
  const { checks, reset } = useChecks(status, agent, runs)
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
  const connected = !!status?.connected
  const ready = !!agent?.available
  // a session answers one message at a time; another session is not held up by it
  const answering = current?.runs.find(isLive)
  // a question from the model can be answered on its card, or by typing where everything else is typed
  const question = answering ? pendingQuestions(answering)[0] : undefined

  // An agent that is not ready may have been fixed a moment ago (signed in, installed), and VS Code
  // only looks now and then by itself: ask it to look when such an agent is chosen.
  const checkAgain = useCallback(() => void api.refreshAgents().catch(() => undefined), [])
  const stuck = connected && !!agent && !agent.available
  useEffect(() => {
    if (stuck) checkAgain()
  }, [stuck, agent?.id, checkAgain])

  // a command or a question can wait on the person for a long time: say so in the tab title
  const approvals = runs.reduce((count, run) => count + pendingApprovals(run).length, 0)
  const questions = runs.reduce((count, run) => count + pendingQuestions(run).length, 0)
  useEffect(() => {
    const waiting = approvals + questions
    const what = questions > 0 && approvals === 0 ? 'Question for you' : approvals > 0 && questions === 0 ? 'Approval needed' : 'Waiting for you'
    document.title = waiting > 0 ? `(${waiting}) ${what} · Triage Agent` : 'Triage Agent'
  }, [approvals, questions])

  const composer = (
    <PromptComposer
      connected={connected}
      agent={agent}
      toolsets={toolsets}
      busy={!!answering}
      mode={current ? 'reply' : 'home'}
      onAnswer={answering && question ? (text) => answer(answering, question, text) : undefined}
      onSend={(request) => agent && void send(request, agent, testMode, current?.key)}
      onStop={() => answering && cancel(answering)}
    />
  )

  return (
    <div className="min-h-screen bg-surface-secondary">
      <AppHeader status={status} agent={agent} unreachable={unreachable} themeMode={mode} onCycleTheme={cycle} />

      {agents.length > 1 && (
        <div className="mx-auto w-full max-w-6xl px-4 pt-6 sm:px-6">
          <AgentSwitch
            agent={agent.id}
            options={agents.map((candidate) => ({
              id: candidate.id,
              label: candidate.label,
              hint: guideFor(candidate).hint,
              // with nothing connected no agent is ready, and a row of grey dots says nothing
              available: connected ? candidate.available : undefined,
            }))}
            onChange={setAgent}
          />
        </div>
      )}

      <main className="mx-auto grid w-full max-w-6xl grid-cols-[minmax(0,1fr)] gap-6 px-4 py-6 sm:px-6 lg:grid-cols-[minmax(0,1fr)_340px]">
        <div className="min-w-0 space-y-6">
          {!ready && <ConnectCard status={status} agent={agent} unreachable={unreachable} onCheckAgain={checkAgain} />}
          {current ? (
            <SessionView session={current} composer={composer} onBack={() => open(null)} onNew={() => open(null)} onDecide={decide} onAnswer={answer} />
          ) : (
            <>
              {composer}
              <SessionList sessions={sessions} onOpen={open} />
            </>
          )}
        </div>

        <aside className="min-w-0 space-y-6">
          <ChecksPanel checks={checks} agentLabel={agent?.label ?? 'Agent'} testMode={testMode} onReset={reset} />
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
          <ClustersPanel clusters={clusters} checking={checking} onRefresh={() => void refresh()} />
          <BridgePanel status={status} agent={agent} />
        </aside>
      </main>
    </div>
  )
}
