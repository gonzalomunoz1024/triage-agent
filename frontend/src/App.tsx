import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react'
import { useAgent, type AgentOption } from './hooks/useAgent'
import { BridgePanel } from './components/BridgePanel'
import { BridgeSession } from './components/chat/BridgeSession'
import { ChecksPanel } from './components/ChecksPanel'
import { ClustersPanel } from './components/ClustersPanel'
import { ConnectCard } from './components/ConnectCard'
import { DevinChecksPanel } from './components/devin/DevinChecksPanel'
import { DevinSession } from './components/devin/DevinSession'
import { ACTIVE, STAGE, WAITS_ON_PERSON } from './components/devin/stage'
import { ErrorBoundary } from './components/ErrorBoundary'
import { MonitorPage } from './components/monitor/MonitorPage'
import { PromptBox, type Composed } from './components/prompt/PromptBox'
import { RepositoriesPanel } from './components/RepositoriesPanel'
import { SetupDrawer } from './components/SetupDrawer'
import { Sidebar, type SessionEntry } from './components/Sidebar'
import { Button, IconButton } from './components/ui/Button'
import { Icon } from './components/ui/Icons'
import { StatusDot } from './components/ui/StatusDot'
import { useBridgeStatus } from './hooks/useBridgeStatus'
import { useChecks } from './hooks/useChecks'
import { useClusters } from './hooks/useClusters'
import { devinWaiting, useDevinSetup, useDevinTriages } from './hooks/useDevin'
import { useDevinOptions } from './hooks/useDevinOptions'
import { clusterKey, usePicks } from './hooks/usePicks'
import { useSessions } from './hooks/useSessions'
import { useProjects } from './hooks/useProjects'
import { useSkills } from './hooks/useSkills'
import { useStored } from './hooks/useStored'
import { useTheme } from './hooks/useTheme'
import { useToolsets } from './hooks/useToolsets'
import { useWatches } from './hooks/useWatches'
import { useWorkspace } from './hooks/useWorkspace'
import { guideFor } from './lib/agents'
import { api } from './lib/api'
import { cx } from './lib/cx'
import { devinApi } from './lib/devinApi'
import { DEVIN_MODES, devinProblem, devinRequest } from './lib/devinRequest'
import { isLive, pendingApprovals, pendingQuestions, waitingOnPerson } from './lib/runs'
import { bridgeSummary, devinReady, devinSummary } from './lib/status'
import { watchApi } from './lib/watchApi'
import type { DevinTriage } from './types/devin'
import type { AgentInfo, ImageUpload, Session, SessionSummary } from './types/triage'
import type { Signal } from './types/watch'

/** Devin is not reached through VS Code, so the backend's agent list does not hold it; the page adds it to the same menu. */
const DEVIN = 'devin'
const DEVIN_HINT = 'in its own machines, through its API'

/** The sidebar stays open from this width up; below it, it slides over the page. */
const WIDE = '(min-width: 1024px)'

const BRIDGE_ENTRY = 'bridge:'
const DEVIN_ENTRY = 'devin:'
/** what the sidebar is told is on screen while the monitoring page is: no session, and not the home page */
const MONITOR_ENTRY = 'monitoring:'

/** A session the app keeps and this page has not opened: all there is to go by is its summary. */
function keptEntry(summary: SessionSummary): SessionEntry {
  const base = { id: BRIDGE_ENTRY + summary.id, title: summary.title, agent: summary.agent ?? '', at: Date.parse(summary.updated), removable: true }
  switch (summary.state) {
    case 'waiting':
      return { ...base, dot: 'warning', pulse: true, state: 'Waiting for you', settled: false, waiting: true }
    case 'working':
      return { ...base, dot: 'muted', pulse: true, state: 'Working', settled: false, waiting: false }
    case 'failed':
      return { ...base, dot: 'error', state: 'Failed', settled: false, waiting: false }
    case 'interrupted':
      return { ...base, dot: 'muted', state: 'Interrupted', settled: false, waiting: false }
    default:
      return { ...base, dot: 'ok', state: '', settled: true, waiting: false }
  }
}

/** A session with an agent in VS Code, as the sidebar lists it. */
function bridgeEntry(session: Session): SessionEntry {
  // while it is being read from the app, it is listed as it was before it was picked
  if (session.opening) return { ...keptEntry(session.opening), id: BRIDGE_ENTRY + session.key }
  const last = session.runs[session.runs.length - 1]
  const base = {
    id: BRIDGE_ENTRY + session.key,
    title: session.title,
    agent: last?.agent.label ?? '',
    // when something last happened in it
    at: last ? Math.max(last.startedAt, last.times[last.times.length - 1] ?? 0) : session.startedAt,
    removable: true,
  }
  if (!last) return { ...base, dot: 'muted', state: '', settled: true, waiting: false }
  if (waitingOnPerson(last) > 0) return { ...base, dot: 'warning', pulse: true, state: 'Waiting for you', settled: false, waiting: true }
  if (isLive(last)) return { ...base, dot: 'muted', pulse: true, state: 'Working', settled: false, waiting: false }
  const failed = last.state === 'error' && !last.events.some((event) => event.type === 'error' && event.code === 'cancelled')
  return { ...base, dot: failed ? 'error' : 'ok', state: failed ? 'Failed' : '', settled: !failed, waiting: false }
}

/** A session with Devin, as the sidebar lists it. */
function devinEntry(triage: DevinTriage): SessionEntry {
  const stage = STAGE[triage.stage]
  const line = triage.request.issue.split('\n').find((candidate) => candidate.trim()) ?? 'Screenshot only'
  return {
    id: DEVIN_ENTRY + triage.id,
    title: triage.session?.title?.replace(/^Triage:\s*/, '') ?? line,
    agent: 'Devin',
    dot: stage.dot,
    pulse: stage.pulse,
    state: stage.label,
    settled: triage.stage === 'DONE' || triage.stage === 'CANCELLED',
    at: Date.parse(triage.createdAt),
    waiting: WAITS_ON_PERSON.has(triage.stage),
  }
}

/** Why Devin cannot take a message in this session right now; nothing when it can. */
function devinBlocked(triage: DevinTriage): string | undefined {
  if (triage.session) return triage.stage === 'CANCELLED' ? 'This session was stopped. Start a new one to carry on.' : undefined
  if (triage.stage === 'REVIEW') return 'Send the evidence to Devin first, with the button above.'
  if (triage.stage === 'FAILED' || triage.stage === 'CANCELLED') return 'This session did not reach Devin. Start a new one to try again.'
  return 'Devin takes messages once its session has started.'
}

export default function App() {
  const { mode, cycle } = useTheme()
  const { status, unreachable } = useBridgeStatus()
  const backendReachable = status !== null
  const { sessions, kept, current, open, send, cancel, decide, answer, forget } = useSessions(backendReachable)
  const runs = useMemo(() => sessions.flatMap((session) => session.runs), [sessions])
  const [agentId, setAgent] = useAgent()
  const [setupOpen, setSetupOpen] = useState(false)

  // Devin sessions keep going whichever session is on screen, so they are followed here
  const devin = useDevinTriages(backendReachable)
  const devinOptions = useDevinOptions()
  const devinSetup = useDevinSetup(backendReachable, agentId === DEVIN || setupOpen || !!devin.selected)

  // the agents in VS Code come from the backend, so a new one shows up here without a change to the page
  const agents = status?.agents ?? []
  /** the agent in VS Code a prompt would go to: the chosen one, or the one the open session last used */
  const lastUsed = current?.runs[current.runs.length - 1]?.agent.id
  const bridgeAgent = agents.find((candidate) => candidate.id === agentId) ?? agents.find((candidate) => candidate.id === lastUsed) ?? agents[0]
  // a session keeps the kind of agent it was started with; on the home page the menu decides
  const onDevin = devin.selected ? true : current ? false : agentId === DEVIN
  const devinAgent: AgentInfo = useMemo(
    () => ({
      id: DEVIN,
      label: 'Devin',
      available: devinReady(devinSetup.status),
      problem: devinSetup.status?.problem,
      models: DEVIN_MODES.map((name) => ({ id: name, name: name[0].toUpperCase() + name.slice(1), vendor: 'devin', family: '', version: '', maxInputTokens: 0 })),
      details: {},
    }),
    [devinSetup.status],
  )
  const agent = onDevin ? devinAgent : bridgeAgent

  const { checks, reset } = useChecks(status, bridgeAgent, runs)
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
  const projects = useProjects(backendReachable)
  const skillNames = useMemo(() => Object.fromEntries((skills?.skills ?? []).map((skill) => [skill.id, skill.name])), [skills])

  // the sidebar: open by choice on a wide screen, over the page on a narrow one
  const [pinned, setPinned] = useStored('triage-sidebar', true)
  const [drawer, setDrawer] = useState(false)
  /** something a send did not get through with, shown under the box it was sent from */
  const [sendError, setSendError] = useState<string | null>(null)
  const [seed, setSeed] = useState<{ id: number; text: string; images?: ImageUpload[] } | undefined>()

  // log monitoring: its page takes the place of a session, and its signals count on the sidebar whatever is on screen
  const [monitoring, setMonitoring] = useState(false)
  const watches = useWatches(backendReachable, monitoring)
  const attention = watches.board?.attention ?? 0
  /** the signal the text in the home box came from: it is marked as triaged when that text is sent */
  const [fromSignal, setFromSignal] = useState<{ id: string; title: string } | null>(null)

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
  const stuck = !onDevin && connected && !!bridgeAgent && !bridgeAgent.available
  useEffect(() => {
    if (stuck) checkAgain()
  }, [stuck, bridgeAgent?.id, checkAgain])

  // a command, a question, or Devin, can wait on the person for a long time: say so in the tab title and by the agent's name
  const devinNeedsYou = devinWaiting(devin.triages)
  const waitingBy: Record<string, number> = { [DEVIN]: devinNeedsYou }
  let approvals = 0
  let questions = 0
  for (const run of runs) {
    const asked = pendingQuestions(run).length
    const toApprove = pendingApprovals(run).length
    approvals += toApprove
    questions += asked
    if (asked + toApprove > 0) waitingBy[run.agent.id] = (waitingBy[run.agent.id] ?? 0) + asked + toApprove
  }
  // a session that waits and is not open on this page: the app says that it waits, not for what
  const keptWaiting = kept.filter((summary) => summary.state === 'waiting').length
  useEffect(() => {
    const waiting = approvals + questions + keptWaiting
    const what =
      keptWaiting > 0 ? 'Waiting for you' : questions > 0 && approvals === 0 ? 'Question for you' : approvals > 0 && questions === 0 ? 'Approval needed' : 'Waiting for you'
    document.title =
      waiting > 0
        ? `(${waiting}) ${what} · Triage Agent`
        : devinNeedsYou > 0
          ? `(${devinNeedsYou}) Devin needs you · Triage Agent`
          : attention > 0
            ? `(${attention}) ${attention === 1 ? 'Signal' : 'Signals'} · Triage Agent`
            : 'Triage Agent'
  }, [approvals, questions, keptWaiting, devinNeedsYou, attention])

  // one menu for every agent: the ones in VS Code as the backend lists them, then Devin
  const vscodeOptions: AgentOption[] = agents.map((candidate) => ({
    id: candidate.id,
    label: candidate.label,
    hint: guideFor(candidate).hint,
    // with nothing connected no agent is ready, and a row of grey dots says nothing
    available: connected ? candidate.available : undefined,
    waiting: waitingBy[candidate.id] ?? 0,
  }))
  const devinOption: AgentOption = {
    id: DEVIN,
    label: 'Devin',
    hint: DEVIN_HINT,
    available: devinSetup.status ? devinReady(devinSetup.status) : undefined,
    waiting: devinNeedsYou,
  }
  // a session carries on with the kind of agent it has: another agent in VS Code can take over one of theirs
  const agentOptions = current ? vscodeOptions : [...vscodeOptions, devinOption]

  // every session there is, whichever agent it is with, the newest first
  const entries = useMemo(
    () => [...sessions.map(bridgeEntry), ...kept.map(keptEntry), ...devin.triages.map(devinEntry)].sort((a, b) => b.at - a.at),
    [sessions, kept, devin.triages],
  )
  /** what the person calls each cluster, for a session that only kept the context it sent */
  const clusterNames = useMemo(() => Object.fromEntries((clusters?.clusters ?? []).map((cluster) => [cluster.context, cluster.name])), [clusters])
  const currentId = devin.selected ? DEVIN_ENTRY + devin.selected.id : current ? BRIDGE_ENTRY + current.key : null
  const selectDevin = devin.select
  const openEntry = useCallback(
    (id: string | null) => {
      setSendError(null)
      setDrawer(false)
      setMonitoring(false)
      if (id?.startsWith(DEVIN_ENTRY)) {
        open(null)
        selectDevin(id.slice(DEVIN_ENTRY.length))
      } else {
        selectDevin(null)
        open(id ? id.slice(BRIDGE_ENTRY.length) : null)
      }
    },
    [open, selectDevin],
  )
  // Shift+Command+O (Shift+Ctrl+O elsewhere) starts a new session from anywhere, as the sidebar says
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if ((event.metaKey || event.ctrlKey) && event.shiftKey && !event.altKey && event.key.toLowerCase() === 'o') {
        event.preventDefault()
        openEntry(null)
      }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [openEntry])

  /**
   * Starts a session about a signal: the home box is filled with what the watch saw, and the
   * cluster it was seen on is picked. Nothing is sent until the person sends it, so they can choose
   * the agent and the repositories, or add what they know.
   */
  const pickCluster = picks.pickCluster
  const triageSignal = useCallback(
    async (signal: Signal) => {
      const detail = await watchApi.signal(signal.id)
      const server = clusters?.contexts.find((context) => context.name === detail.watch.context)?.server
      const cluster =
        clusters?.clusters.find((candidate) => candidate.context === detail.watch.context) ??
        clusters?.clusters.find((candidate) => server !== undefined && candidate.server === server) ??
        clusters?.clusters.find((candidate) => candidate.name === detail.watch.cluster)
      if (cluster) pickCluster(clusterKey(cluster))
      setFromSignal({ id: signal.id, title: detail.signal.title })
      openEntry(null)
      setSeed({ id: Date.now(), text: detail.prompt })
    },
    [clusters, pickCluster, openEntry],
  )
  const markSignal = watches.mark

  /** What the home box holds, sent to the chosen agent: this starts a session and opens it. */
  const start = async (composed: Composed) => {
    setSendError(null)
    const signal = fromSignal
    setFromSignal(null)
    /** the signal the text came from now has a session: its row says so and leads there */
    const triaged = (entry: string | undefined) => {
      if (signal && entry) void markSignal(signal.id, 'triaged', entry).catch(() => undefined)
    }
    if (agentId !== DEVIN) {
      if (bridgeAgent) void send(composed, bridgeAgent, testMode, undefined, picks.picks).then((conversation) => triaged(conversation && BRIDGE_ENTRY + conversation))
      return
    }
    const guidance = (composed.skills ?? []).flatMap((id) => {
      const skill = skills?.skills.find((candidate) => candidate.id === id)
      return skill ? [{ name: skill.name, body: skill.body }] : []
    })
    try {
      const request = devinRequest({ prompt: composed.prompt, images: composed.images ?? [], mode: composed.modelId, skills: guidance }, picks.picks, repos.workspace, devinOptions.options)
      const triage = await devinApi.start(request)
      devin.upsert(triage)
      openEntry(DEVIN_ENTRY + triage.id)
      triaged(DEVIN_ENTRY + triage.id)
    } catch (failure) {
      // the box emptied itself when it sent: what was typed goes back in, with its pictures
      setFromSignal(signal)
      setSeed({ id: Date.now(), text: composed.prompt, images: composed.images })
      setSendError(failure instanceof Error ? failure.message : String(failure))
    }
  }

  /** A message into the Devin session on screen. A skill attached to it rides along as text. */
  const messageDevin = async (triage: DevinTriage, composed: Composed) => {
    setSendError(null)
    const attached = (composed.skills ?? []).flatMap((id) => {
      const skill = skills?.skills.find((candidate) => candidate.id === id)
      return skill ? [`Follow this skill: ${skill.name}\n\n${skill.body}`] : []
    })
    try {
      // pictures ride along as they are: the app uploads them to Devin
      devin.upsert(await devinApi.message(triage.id, [composed.prompt, ...attached].join('\n\n'), composed.images))
    } catch (failure) {
      setSeed({ id: Date.now(), text: composed.prompt, images: composed.images })
      setSendError(failure instanceof Error ? failure.message : String(failure))
    }
  }

  const stopDevin = (triage: DevinTriage) =>
    void devinApi
      .cancel(triage.id)
      .then(devin.upsert)
      .catch((failure) => setSendError(failure instanceof Error ? failure.message : String(failure)))

  const summary = onDevin ? devinSummary(devinSetup.status, devinSetup.checking, unreachable) : bridgeSummary(status, bridgeAgent, unreachable)
  const sidebar = (hide: () => void) => (
    <Sidebar
      entries={entries}
      current={monitoring ? MONITOR_ENTRY : currentId}
      monitoring={{
        active: monitoring,
        attention,
        onOpen: () => {
          setDrawer(false)
          setSendError(null)
          setMonitoring(true)
        },
      }}
      onOpen={openEntry}
      onRemove={(id) => forget(id.slice(BRIDGE_ENTRY.length))}
      onNew={() => openEntry(null)}
      summary={summary}
      onSetup={() => {
        setDrawer(false)
        setSetupOpen(true)
      }}
      themeMode={mode}
      onCycleTheme={cycle}
      onHide={hide}
    />
  )
  // the way back to a sidebar that is out of sight: always on a narrow screen, by choice on a wide one
  const menu = (
    <IconButton
      label="Show the sessions"
      onClick={() => (window.matchMedia(WIDE).matches ? setPinned(true) : setDrawer(true))}
      className={cx('-ml-1 shrink-0', pinned && 'lg:hidden')}
    >
      <Icon name="sidebar" size={17} />
    </IconButton>
  )

  /** Why the chosen agent cannot take a prompt. The line above the box says it, and so does the box when asked to send. */
  const unready: string | undefined = ready
    ? undefined
    : unreachable
      ? 'The page cannot reach the Triage Agent backend.'
      : onDevin
        ? (devinSetup.status?.problem ?? `${summary.label}.`)
        : connected && bridgeAgent
          ? `VS Code is connected, but ${bridgeAgent.label} is not ready yet.`
          : 'VS Code is not connected yet, so there is nobody to send a prompt to.'
  /** A line above the box when the chosen agent cannot take a prompt, with the way to fix it. */
  const notice: ReactNode = !ready && (
    <div role="status" className="flex items-center gap-3 rounded-lg bg-accent-tint px-3.5 py-2.5 text-caption text-primary">
      <StatusDot kind={summary.kind} pulse={summary.pulse} />
      <span className="min-w-0 flex-1">
        {unready}
      </span>
      <Button size="sm" variant="capsule" className="shrink-0 bg-surface" onClick={() => setSetupOpen(true)}>
        {onDevin ? 'Set up Devin' : 'How to connect'}
      </Button>
    </div>
  )
  const failed = sendError && (
    <p role="alert" className="mt-3 flex items-start gap-2 rounded-lg bg-critical-tint px-3.5 py-2.5 text-caption text-primary">
      <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
      <span className="min-w-0 break-words">{sendError}</span>
    </p>
  )

  const problem = devinProblem(picks.picks, devinOptions.options)
  const namespace = devinOptions.options.namespace.trim()
  const shared = {
    connected,
    agent,
    unready,
    toolsets,
    workspace: repos.workspace,
    clusters,
    checkingClusters: checking,
    onRefreshClusters: refresh,
    picks,
    skills,
    onRefreshSkills: () => void refreshSkills(),
    seed,
    onSeeded: () => setSeed(undefined),
  }
  const homeBox = (
    <PromptBox
      {...shared}
      mode="home"
      projects={projects}
      agents={agentOptions}
      onAgent={setAgent}
      busy={false}
      devin={
        agentId === DEVIN
          ? { state: devinOptions, playbooks: devinSetup.playbooks, playbooksError: devinSetup.playbooksError, problem }
          : undefined
      }
      samples={entries.length === 0}
      onSend={(composed) => void start(composed)}
      onStop={() => undefined}
      notes={
        <>
          {fromSignal && (
            <p className="mt-3 flex items-center justify-center gap-2 text-caption text-tertiary">
              <Icon name="activity" size={13} className="shrink-0" />
              <span className="min-w-0 truncate">From the signal “{fromSignal.title}”. It is marked as triaged when you send.</span>
              <button type="button" onClick={() => setFromSignal(null)} className="shrink-0 font-medium text-accent hover:underline">
                Not from it
              </button>
            </p>
          )}
          {agentId === DEVIN && (
            <p className="mt-3 flex items-start justify-center gap-2 text-center text-caption text-tertiary">
              <Icon name="info" size={13} className="mt-px shrink-0" />
              <span>
                {problem ??
                  (namespace
                    ? `The app collects evidence from namespace ${namespace}${
                        picks.picks.clusters.length > 1 && !devinOptions.options.environmentContext
                          ? ` on ${picks.picks.clusters[0].name}, the first cluster picked: Devin gets one cluster's evidence for now`
                          : ''
                      }${devinOptions.options.review ? ', then shows it to you before anything is sent.' : ' and sends it to Devin.'}`
                    : 'No namespace is named under Options, so Devin gets the repositories and no evidence from a cluster.')}
              </span>
            </p>
          )}
          {failed}
        </>
      }
    />
  )

  let page: ReactNode
  if (monitoring) {
    page = <MonitorPage watches={watches} clusters={clusters} menu={menu} onTriage={triageSignal} onOpenSession={openEntry} />
  } else if (devin.selected) {
    const triage = devin.selected
    page = (
      <DevinSession
        key={triage.id}
        triage={triage}
        testMode={!!devinSetup.status?.standIn}
        shellCommands={!!devinSetup.status?.shellCommands}
        menu={menu}
        onChange={devin.upsert}
        onStartAgain={(old) => {
          setAgent(DEVIN)
          openEntry(null)
          setSeed({ id: Date.now(), text: old.request.issue })
        }}
        composer={
          <>
            <PromptBox
              {...shared}
              mode="reply"
              plain
              agents={[]}
              onAgent={setAgent}
              busy={false}
              stoppable={ACTIVE.has(triage.stage) || triage.stage === 'REVIEW'}
              blocked={devinBlocked(triage)}
              onSend={(composed) => void messageDevin(triage, composed)}
              onStop={() => stopDevin(triage)}
            />
            {failed}
          </>
        }
      />
    )
  } else if (current) {
    page = (
      <BridgeSession
        key={current.key}
        session={current}
        skillNames={skillNames}
        clusterNames={clusterNames}
        workspace={repos.workspace}
        menu={menu}
        notice={notice}
        onDecide={decide}
        onAnswer={answer}
        composer={
          <PromptBox
            {...shared}
            mode="reply"
            agents={agentOptions}
            onAgent={setAgent}
            busy={!!answering}
            blocked={current.opening ? 'Opening the session…' : current.problem ? 'This session could not be opened.' : undefined}
            onAnswer={answering && question ? (text) => answer(answering, question, text) : undefined}
            onSend={(composed) => bridgeAgent && void send(composed, bridgeAgent, testMode, current.key, picks.picks)}
            onStop={() => answering && cancel(answering)}
          />
        }
      />
    )
  } else {
    page = (
      <div className="flex h-full min-h-0 flex-col">
        <header className="flex h-13 shrink-0 items-center px-3 sm:px-5">{menu}</header>
        <div className="min-h-0 flex-1 overflow-y-auto">
          <div className="mx-auto flex min-h-full w-full max-w-measure flex-col px-4 pb-[20vh] sm:px-6">
            <div className="min-h-10">{notice}</div>
            <div className="flex flex-1 flex-col justify-center pt-8">
              <h1 className="sr-only">New session</h1>
              <svg viewBox="0 0 100 100" width="44" height="44" className="mx-auto mb-7 text-tertiary opacity-40" aria-hidden="true">
                <path d="M50 12 90 82H10z" fill="none" stroke="currentColor" strokeWidth="6" strokeLinejoin="round" opacity="0.6" />
                <circle cx="50" cy="58" r="10" fill="currentColor" />
              </svg>
              {homeBox}
            </div>
          </div>
        </div>
      </div>
    )
  }

  return (
    // pinned to the window and clipped, not scrollable: whatever a session holds, the page cannot slide
    // sideways and take the sidebar out of sight
    <div className="fixed inset-0 flex overflow-clip bg-surface text-primary">
      <div className={pinned ? 'hidden lg:flex' : 'hidden'}>{sidebar(() => setPinned(false))}</div>
      {drawer && (
        <div className="fixed inset-0 z-50 lg:hidden">
          <div className="material-scrim animate-fade-in-slow absolute inset-0" onClick={() => setDrawer(false)} aria-hidden="true" />
          <div className="absolute inset-y-0 left-0 shadow-lg">{sidebar(() => setDrawer(false))}</div>
        </div>
      )}
      <main className="min-w-0 flex-1 overflow-x-clip">
        {/* a session that cannot be drawn says so in its place; the sidebar and every other session stay */}
        <ErrorBoundary
          key={monitoring ? MONITOR_ENTRY : (currentId ?? 'home')}
          what={monitoring ? 'The monitoring page' : currentId ? 'This session' : 'This page'}
          size="page"
          onLeave={monitoring || currentId ? () => openEntry(null) : undefined}
          leaveLabel="New session"
        >
          {page}
        </ErrorBoundary>
      </main>

      <SetupDrawer open={setupOpen} onClose={() => setSetupOpen(false)}>
        {!bridgeAgent?.available && <ConnectCard status={status} agent={bridgeAgent} unreachable={unreachable} onCheckAgain={checkAgain} />}
        <ChecksPanel checks={checks} agentLabel={bridgeAgent?.label ?? 'Agent'} testMode={testMode} onReset={reset} />
        <DevinChecksPanel
          status={devinSetup.status}
          checks={devinSetup.checks}
          error={devinSetup.checksError}
          checking={devinSetup.checking}
          onRun={(uploads) => void (uploads ? devinSetup.runChecks(true) : devinSetup.check())}
        />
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
        <BridgePanel status={status} agent={bridgeAgent} />
      </SetupDrawer>
    </div>
  )
}
