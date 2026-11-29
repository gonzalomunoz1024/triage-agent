import { useMemo, useRef, useState, type ReactNode } from 'react'
import { useChanges } from '../../hooks/useChanges'
import { useStored } from '../../hooks/useStored'
import { cx } from '../../lib/cx'
import { isLive, waitingOnPerson } from '../../lib/runs'
import { changedFiles, sessionWork } from '../../lib/work'
import type { Run, Session, WorkspaceStatus } from '../../types/triage'
import { Chip, Spinner } from '../prompt/parts'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { WORK_TABS, WorkPane, type WorkTab } from '../work/WorkPane'
import { Thread } from './Thread'
import { Turn } from './Turn'

interface Props {
  session: Session
  /** the box the person carries the session on with */
  composer: ReactNode
  /** shown above the conversation when the agent cannot take the next message */
  notice?: ReactNode
  /** the name of each skill by its id */
  skillNames?: Record<string, string>
  /** what the person calls each cluster, by the context that was sent for it */
  clusterNames?: Record<string, string>
  /** the button that brings the sidebar back, while it is out of sight */
  menu?: ReactNode
  /** the folder the app keeps repositories in, to know which of them a file the agent changed belongs to */
  workspace?: WorkspaceStatus | null
  onDecide: (run: Run, callId: string, approve: boolean) => void
  onAnswer: (run: Run, callId: string, text: string) => void
}

/** A session with an agent in VS Code: every message and what came back for it, oldest first. */
export function BridgeSession({ session, composer, notice, skillNames, clusterNames, menu, workspace = null, onDecide, onAnswer }: Props) {
  const last = session.runs[session.runs.length - 1]
  const waiting = last ? waitingOnPerson(last) > 0 : false
  const working = last ? isLive(last) : false
  const { repos, clusters } = session.picks

  // the work pane: open or not, and on which tab, is the person's choice and outlives the session
  const [kept, keep] = useStored<{ open?: boolean; tab?: WorkTab }>('triage-work-pane', {})
  const paneOpen = kept?.open === true
  const tab: WorkTab = WORK_TABS.includes(kept?.tab as WorkTab) ? (kept.tab as WorkTab) : 'changes'
  const work = useMemo(() => sessionWork(session, workspace), [session, workspace])
  // closed, only the count on the button is needed; the changes themselves are read for the tab that shows them
  const changes = useChanges(work.repos, work.done, paneOpen && tab === 'changes')
  const changed = changedFiles(changes.changes)
  const workButton = useRef<HTMLButtonElement>(null)
  /** it was opened by hand just now, not found open */
  const [opened, setOpened] = useState(false)
  const closePane = () => {
    keep({ open: false, tab })
    setOpened(false)
    workButton.current?.focus()
  }
  return (
    <Thread
      title={session.title}
      menu={menu}
      status={
        <>
          {(waiting || working) && <StatusDot kind={waiting ? 'warning' : 'muted'} pulse className="h-1.5 w-1.5" />}
          <span className="truncate">
            {last?.agent.label ?? session.opening?.agent}
            {waiting ? ' · waiting for you' : working ? ' · working' : ''}
          </span>
        </>
      }
      actions={
        <button
          ref={workButton}
          type="button"
          aria-label="Work"
          aria-pressed={paneOpen}
          aria-describedby={changed > 0 ? 'work-changed' : undefined}
          title="What the agent ran, read and changed"
          onClick={() => {
            if (paneOpen) return closePane()
            keep({ open: true, tab })
            setOpened(true)
          }}
          className={cx(
            'inline-flex h-8 select-none items-center gap-1.5 rounded-full border px-3 text-caption font-medium transition-all duration-150 active:scale-[0.97]',
            paneOpen ? 'border-transparent bg-surface-secondary text-primary' : 'border-stroke-light text-secondary hover:bg-surface-secondary hover:text-primary',
          )}
        >
          <Icon name="pane" size={15} />
          Work
          {changed > 0 && (
            <span id="work-changed" className="-mr-1 flex h-[18px] min-w-[18px] items-center justify-center rounded-full bg-accent px-1.5 text-caption font-semibold tabular-nums text-white">
              {changed}
              <span className="sr-only">{changed === 1 ? ' file changed' : ' files changed'}</span>
            </span>
          )}
        </button>
      }
      pane={paneOpen && <WorkPane session={session} work={work} changes={changes} tab={tab} onTab={(next) => keep({ open: true, tab: next })} onClose={closePane} takeFocus={opened} />}
      picked={
        repos.length + clusters.length > 0 && (
          <>
            {repos.map((repo) => (
              <Chip key={`repo:${repo.name}`} tone="outline" icon={<Icon name="branch" size={12} />} title={`Repository ${repo.name}`}>
                <span className="truncate">{repo.name}</span>
                {repo.branch && <span className="truncate font-mono text-caption2 font-normal opacity-70">{repo.branch}</span>}
              </Chip>
            ))}
            {clusters.map((cluster) => (
              <Chip key={`cluster:${cluster.context}`} tone="outline" icon={<Icon name="cube" size={12} />} title={`Cluster ${cluster.name}`}>
                {/* a session read back from the app knows the context only: say the cluster's name when it is still known */}
                <span className="truncate">{cluster.name === cluster.context ? (clusterNames?.[cluster.context] ?? cluster.name) : cluster.name}</span>
              </Chip>
            ))}
          </>
        )
      }
      composer={composer}
      size={session.runs.length}
      progress={last?.events.length ?? 0}
    >
      {notice}
      {session.opening && (
        <p role="status" className="flex items-center gap-2 text-footnote text-secondary">
          <Spinner size={12} />
          Opening the session…
        </p>
      )}
      {session.problem && (
        <p role="alert" className="flex items-start gap-2 rounded-lg bg-critical-tint px-3.5 py-2.5 text-caption text-primary">
          <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
          <span className="min-w-0 break-words">This session could not be opened: {session.problem}</span>
        </p>
      )}
      {session.runs.map((run) => (
        <Turn
          key={run.key}
          run={run}
          skillNames={skillNames}
          onDecide={(callId, approve) => onDecide(run, callId, approve)}
          onAnswer={(callId, text) => onAnswer(run, callId, text)}
        />
      ))}
    </Thread>
  )
}
