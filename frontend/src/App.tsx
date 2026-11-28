import { useCallback, useEffect, useMemo, useState } from 'react'
import { useAgent, type AgentOption } from './hooks/useAgent'
import { AppHeader } from './components/AppHeader'
import { BridgePanel } from './components/BridgePanel'
import { ChecksPanel } from './components/ChecksPanel'
import { ClustersPanel } from './components/ClustersPanel'
import { ConnectCard } from './components/ConnectCard'
import { PromptBox } from './components/prompt/PromptBox'
import { RepositoriesPanel } from './components/RepositoriesPanel'
import { SessionList } from './components/SessionList'
import { SessionView } from './components/SessionView'
import { SetupDrawer } from './components/SetupDrawer'
import { useBridgeStatus } from './hooks/useBridgeStatus'
import { useChecks } from './hooks/useChecks'
import { useClusters } from './hooks/useClusters'
import { usePicks } from './hooks/usePicks'
import { useSessions } from './hooks/useSessions'
import { useSkills } from './hooks/useSkills'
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
  const picks = usePicks(repos.workspace, clusters, repos.refresh)
  const { skills, refresh: refreshSkills } = useSkills(backendReachable)
  const skillNames = useMemo(() => Object.fromEntries((skills?.skills ?? []).map((skill) => [skill.id, skill.name])), [skills])
  const [setupOpen, setSetupOpen] = useState(false)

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

  // one entry per agent: a new agent is one more entry here
  const agentOptions: AgentOption[] = agents.map((candidate) => ({
    id: candidate.id,
    label: candidate.label,
    hint: guideFor(candidate).hint,
    // with nothing connected no agent is ready, and a row of grey dots says nothing
    available: connected ? candidate.available : undefined,
  }))

  const box = (
    <PromptBox
      connected={connected}
      agent={agent}
      agents={agentOptions}
      onAgent={setAgent}
      toolsets={toolsets}
      busy={!!answering}
      mode={current ? 'reply' : 'home'}
      onAnswer={answering && question ? (text) => answer(answering, question, text) : undefined}
      onSend={(request) => agent && void send(request, agent, testMode, current?.key, picks.picks)}
      onStop={() => answering && cancel(answering)}
      workspace={repos.workspace}
      clusters={clusters}
      checkingClusters={checking}
      onRefreshClusters={refresh}
      picks={picks}
      skills={skills}
      onRefreshSkills={() => void refreshSkills()}
    />
  )
  const connect = !ready && <ConnectCard status={status} agent={agent} unreachable={unreachable} onCheckAgain={checkAgain} />

  return (
    <div className="min-h-screen bg-surface-secondary">
      <AppHeader
        status={status}
        agent={agent}
        unreachable={unreachable}
        themeMode={mode}
        onCycleTheme={cycle}
        onOpenSetup={() => setSetupOpen(true)}
        onHome={() => open(null)}
      />

      <main className="mx-auto w-full max-w-3xl px-4 pb-10 sm:px-6">
        {current ? (
          <div className="space-y-6 pt-6">
            {connect}
            <SessionView
              session={current}
              composer={box}
              skillNames={skillNames}
              onBack={() => open(null)}
              onNew={() => open(null)}
              onDecide={decide}
              onAnswer={answer}
            />
          </div>
        ) : (
          <div className="pt-[clamp(2rem,11vh,7rem)]">
            <h1 className="text-center text-title1 font-semibold tracking-tight text-primary sm:text-large-title">What should we look into?</h1>
            <p className="mx-auto mt-2 max-w-xl text-center text-subheadline text-secondary">
              Pick the repositories and clusters, attach a skill with <span className="font-mono text-footnote">!</span>, and say what is wrong.
            </p>
            <div className="mt-8 space-y-4">
              {connect}
              {box}
            </div>
            <div className="mt-12">
              <SessionList sessions={sessions} onOpen={open} />
            </div>
          </div>
        )}
      </main>

      <SetupDrawer open={setupOpen} onClose={() => setSetupOpen(false)}>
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
        <ClustersPanel
          clusters={clusters}
          checking={checking}
          picked={picks.clusterKeys}
          onToggle={picks.toggleCluster}
          onPick={picks.pickCluster}
          onRefresh={refresh}
        />
        <BridgePanel status={status} agent={agent} />
      </SetupDrawer>
    </div>
  )
}
