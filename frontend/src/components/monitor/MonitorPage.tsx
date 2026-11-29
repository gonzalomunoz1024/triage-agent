import { useState, type ReactNode } from 'react'
import type { WatchesState } from '../../hooks/useWatches'
import { cx } from '../../lib/cx'
import type { ClusterStatus } from '../../types/triage'
import type { Signal, WatchView } from '../../types/watch'
import { Button, IconButton } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { LogTail } from './LogTail'
import { clock, kindLabel, SEVERITY, since, standing, where } from './parts'
import { WatchForm } from './WatchForm'

interface Props {
  watches: WatchesState
  clusters: ClusterStatus | null
  /** the way back to a sidebar that is out of sight */
  menu: ReactNode
  /** starts a session about a signal; rejects with the reason when it cannot */
  onTriage: (signal: Signal) => Promise<void>
  /** opens the session a signal was triaged in, by the id of its entry in the sidebar */
  onOpenSession: (entry: string) => void
}

/**
 * Log monitoring: the namespaces the app keeps an eye on, the trouble it found in them, and the way
 * from a piece of trouble to a session about it.
 */
export function MonitorPage({ watches, clusters, menu, onTriage, onOpenSession }: Props) {
  const { board } = watches
  const [adding, setAdding] = useState(false)
  const [everything, setEverything] = useState(false)
  const all = board?.signals ?? []
  const open = all.filter((signal) => signal.state === 'open')
  const shown = everything ? all : open
  const watched = board?.watches ?? []
  const byId = new Map(watched.map((watch) => [watch.id, watch]))
  const nothingYet = board !== null && watched.length === 0

  return (
    <div className="flex h-full min-h-0 flex-col">
      <header className="flex h-13 shrink-0 items-center gap-2 px-3 sm:px-5">
        {menu}
        <h1 className="min-w-0 flex-1 truncate text-subheadline font-semibold tracking-tight text-primary">Monitoring</h1>
        {!nothingYet && !adding && (
          <Button size="sm" variant="capsule" onClick={() => setAdding(true)}>
            <Icon name="plus" size={13} />
            Add a watch
          </Button>
        )}
      </header>
      <div className="min-h-0 flex-1 overflow-y-auto">
        <div className="mx-auto w-full max-w-3xl px-4 pb-20 sm:px-6">
          {board && !board.enabled && (
            <p role="status" className="mb-4 flex items-start gap-2 rounded-lg bg-warning-tint px-3.5 py-2.5 text-caption text-primary">
              <Icon name="info" size={14} className="mt-px shrink-0 text-warning" />
              Watching is switched off in the settings (TRIAGE_WATCH_ENABLED=false). Watches are kept, and looked at only when you press “Look now”.
            </p>
          )}

          {nothingYet && !adding && (
            <div className="flex flex-col items-center px-4 pb-6 pt-[14vh] text-center">
              <span className="flex h-12 w-12 items-center justify-center rounded-full bg-accent-tint text-accent">
                <Icon name="activity" size={22} />
              </span>
              <h2 className="mt-4 text-title3 font-semibold text-primary">Nothing is watched yet</h2>
              <p className="mt-2 max-w-md text-footnote text-secondary">
                Name a namespace and the app looks at it every {board?.pollSeconds ?? 30} seconds: pods that crash, restart or cannot start, warning events, and errors in the logs. One
                press turns what it finds into a session.
              </p>
              <p className="mt-2 max-w-md text-caption text-tertiary">It uses your own oc login and only reads. Nothing in a cluster is changed, and nothing stays connected.</p>
              <Button variant="primary" className="mt-5" onClick={() => setAdding(true)}>
                Add a watch
              </Button>
            </div>
          )}

          {adding && <WatchForm clusters={clusters} pollSeconds={board?.pollSeconds ?? 30} onAdd={watches.add} onClose={() => setAdding(false)} />}

          {watched.length > 0 && (
            <section aria-label="Watches" className={cx(adding && 'mt-6')}>
              <h2 className="mb-2 flex items-baseline gap-2 text-footnote font-semibold text-primary">
                Watches
                <span className="text-caption font-normal text-tertiary">
                  {board?.enabled ? `looked at every ${board.pollSeconds} seconds, read-only` : 'not looked at by themselves'}
                </span>
              </h2>
              <ul className="grid gap-2.5">
                {watched.map((watch) => (
                  <WatchCard key={watch.id} watch={watch} watches={watches} />
                ))}
              </ul>
            </section>
          )}

          {watched.length > 0 && (
            <section aria-label="Signals" className="mt-8">
              <div className="mb-2 flex items-center gap-3">
                <h2 className="min-w-0 flex-1 text-footnote font-semibold text-primary">Signals</h2>
                <div role="group" aria-label="Which signals" className="flex rounded-full bg-surface-secondary p-0.5 text-caption">
                  {[
                    { all: false, label: 'Open', count: open.length },
                    { all: true, label: 'All', count: all.length },
                  ].map((tab) => (
                    <button
                      key={tab.label}
                      type="button"
                      aria-pressed={everything === tab.all}
                      onClick={() => setEverything(tab.all)}
                      className={cx('rounded-full px-3 py-1 transition-colors', everything === tab.all ? 'bg-surface font-medium text-primary shadow-sm' : 'text-secondary hover:text-primary')}
                    >
                      {tab.label} <span className="tabular-nums text-tertiary">{tab.count}</span>
                    </button>
                  ))}
                </div>
              </div>
              {shown.length === 0 ? (
                <p className="rounded-lg border border-dashed border-stroke px-4 py-6 text-center text-caption text-tertiary">
                  {all.length === 0
                    ? 'No signals. When a pod crashes, restarts, cannot start or logs an error, it shows here.'
                    : 'Nothing is open. What you triaged or dismissed is under “All”.'}
                </p>
              ) : (
                <ul className="divide-y divide-stroke-light rounded-lg border border-stroke-light bg-surface shadow-card">
                  {shown.map((signal) => (
                    <SignalRow key={signal.id} signal={signal} watch={byId.get(signal.watchId)} watches={watches} onTriage={onTriage} onOpenSession={onOpenSession} />
                  ))}
                </ul>
              )}
            </section>
          )}
        </div>
      </div>
    </div>
  )
}

/** One watched namespace: how it stands, and what can be done with it. */
function WatchCard({ watch, watches }: { watch: WatchView; watches: WatchesState }) {
  const [busy, setBusy] = useState<'look' | 'pause' | 'remove' | null>(null)
  const [asking, setAsking] = useState(false)
  const [logs, setLogs] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const stands = standing(watch)

  const run = (what: 'look' | 'pause' | 'remove', job: () => Promise<unknown>) => {
    setBusy(what)
    setProblem(null)
    job()
      .catch((failure: unknown) => setProblem(failure instanceof Error ? failure.message : String(failure)))
      .finally(() => setBusy(null))
  }

  return (
    <li data-watch={watch.namespace} className="rounded-lg border border-stroke-light bg-surface shadow-card">
      <div className="flex items-start gap-3 px-4 pb-2.5 pt-3">
        <StatusDot kind={stands.dot} pulse={stands.pulse || busy === 'look'} className="mt-[7px]" />
        <div className="min-w-0 flex-1">
          <p className="flex flex-wrap items-baseline gap-x-2">
            <span className="break-all text-footnote font-semibold text-primary">{watch.namespace}</span>
            <span className="text-caption text-tertiary">on {watch.cluster}</span>
            {watch.selector && <code className="rounded-sm bg-surface-secondary px-1.5 py-px font-mono text-caption2 text-secondary">{watch.selector}</code>}
          </p>
          <p className={cx('mt-0.5 break-words text-caption', stands.trouble ? 'text-primary' : 'text-secondary')}>{stands.line}</p>
          {watch.patterns.length > 0 && (
            <p className="mt-0.5 truncate text-caption2 text-tertiary" title={watch.patterns.join('\n')}>
              Also raises a signal for: {watch.patterns.join(', ')}
            </p>
          )}
        </div>
        <div className="-mr-1.5 -mt-1 flex shrink-0 items-center">
          <IconButton label="Look now" disabled={busy !== null} onClick={() => run('look', () => watches.check(watch.id))}>
            <Icon name="refresh" size={15} className={busy === 'look' ? 'animate-spin' : undefined} />
          </IconButton>
          <IconButton label={watch.paused ? 'Watch again' : 'Pause'} disabled={busy !== null} onClick={() => run('pause', () => watches.pause(watch.id, !watch.paused))}>
            <Icon name={watch.paused ? 'play' : 'pause'} size={15} />
          </IconButton>
          <IconButton label="Stop watching" disabled={busy !== null} onClick={() => setAsking(true)}>
            <Icon name="close" size={14} />
          </IconButton>
        </div>
      </div>
      {asking && (
        <div className="flex items-center gap-2 px-4 pb-2.5 pl-9 text-caption text-secondary">
          <span className="min-w-0 flex-1">Stop watching it? Its signals go with it.</span>
          <Button size="sm" variant="ghost" onClick={() => setAsking(false)}>
            Keep
          </Button>
          <Button size="sm" variant="ghost" className="text-critical hover:bg-critical-tint hover:text-critical" onClick={() => run('remove', () => watches.remove(watch.id))}>
            Stop watching
          </Button>
        </div>
      )}
      {problem && (
        <p role="alert" className="px-4 pb-2.5 pl-9 text-caption text-critical">
          {problem}
        </p>
      )}
      <div className="flex items-center gap-3 border-t border-stroke-light px-4 py-1.5 pl-9 text-caption">
        <button type="button" aria-expanded={logs} onClick={() => setLogs(!logs)} className="flex items-center gap-1 font-medium text-accent hover:underline">
          {logs ? 'Hide the log' : 'Show the log'}
          <Icon name="chevron-down" size={11} className={cx('transition-transform', logs && 'rotate-180')} />
        </button>
        <span className="ml-auto text-tertiary">{watch.open === 0 ? 'No open signals' : watch.open === 1 ? '1 open signal' : `${watch.open} open signals`}</span>
      </div>
      {logs && <LogTail watchId={watch.id} />}
    </li>
  )
}

/** One piece of trouble: what it is, the lines that show it, and what to do about it. */
function SignalRow({
  signal,
  watch,
  watches,
  onTriage,
  onOpenSession,
}: {
  signal: Signal
  watch: WatchView | undefined
  watches: WatchesState
  onTriage: (signal: Signal) => Promise<void>
  onOpenSession: (entry: string) => void
}) {
  const [seen, setSeen] = useState(false)
  const [busy, setBusy] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const severity = SEVERITY[signal.severity] ?? SEVERITY.info
  const settled = signal.state !== 'open'

  const run = (job: () => Promise<unknown>) => {
    setBusy(true)
    setProblem(null)
    job()
      .catch((failure: unknown) => setProblem(failure instanceof Error ? failure.message : String(failure)))
      .finally(() => setBusy(false))
  }

  const facts = [
    kindLabel(signal.kind),
    watch ? where(watch) : undefined,
    signal.count === 1 ? 'seen once' : `seen ${signal.count} times`,
    signal.count === 1 ? since(signal.lastSeen) : `first ${clock(signal.firstSeen)}, last ${since(signal.lastSeen)}`,
  ].filter(Boolean)

  return (
    <li data-kind={signal.kind} data-state={signal.state} className={cx('px-4 py-3', settled && 'bg-surface-tertiary')}>
      <div className="flex flex-wrap items-start gap-x-3 gap-y-2">
        <StatusDot kind={settled ? 'muted' : severity.dot} className="mt-[7px]" />
        <div className="min-w-0 flex-1 basis-64">
          <p className={cx('break-words text-footnote font-medium', settled ? 'text-secondary' : 'text-primary')}>
            <span className="sr-only">{severity.label}: </span>
            {signal.title}
          </p>
          <p className="mt-0.5 text-caption text-tertiary">
            {settled && <span className="mr-1.5 rounded-full bg-surface-secondary px-1.5 py-px text-caption2 font-medium text-secondary">{signal.state === 'triaged' ? 'Triaged' : 'Dismissed'}</span>}
            {facts.join(' · ')}
          </p>
          {signal.samples.length > 0 && (
            <button type="button" aria-expanded={seen} onClick={() => setSeen(!seen)} className="mt-1 flex items-center gap-1 text-caption font-medium text-accent hover:underline">
              {seen ? 'Hide' : 'Show'} what the watch saw
              <Icon name="chevron-down" size={11} className={cx('transition-transform', seen && 'rotate-180')} />
            </button>
          )}
        </div>
        <div className="ml-5 flex shrink-0 items-center gap-1">
          {signal.state === 'open' && (
            <>
              <Button size="sm" variant="primary" disabled={busy} onClick={() => run(() => onTriage(signal))}>
                Triage this
              </Button>
              <Button size="sm" variant="ghost" disabled={busy} onClick={() => run(() => watches.mark(signal.id, 'dismissed'))}>
                Dismiss
              </Button>
            </>
          )}
          {signal.state === 'triaged' && signal.session && (
            <Button size="sm" variant="capsule" onClick={() => onOpenSession(signal.session as string)}>
              Open the session
            </Button>
          )}
          {settled && (
            <Button size="sm" variant="ghost" disabled={busy} onClick={() => run(() => watches.mark(signal.id, 'open'))}>
              Reopen
            </Button>
          )}
        </div>
      </div>
      {seen && signal.samples.length > 0 && (
        <pre className="ml-5 mt-2 max-h-72 overflow-auto whitespace-pre-wrap break-words rounded-sm bg-surface-secondary p-3 font-mono text-caption2 leading-[1.55] text-secondary [tab-size:4]">
          {signal.samples.join('\n')}
        </pre>
      )}
      {problem && (
        <p role="alert" className="ml-5 mt-1.5 text-caption text-critical">
          {problem}
        </p>
      )}
    </li>
  )
}
