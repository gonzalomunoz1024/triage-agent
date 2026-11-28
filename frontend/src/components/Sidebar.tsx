import { useState } from 'react'
import type { ThemeMode } from '../hooks/useTheme'
import { cx } from '../lib/cx'
import type { Summary } from '../lib/status'
import { ThemeToggle } from './ThemeToggle'
import { IconButton } from './ui/Button'
import { Icon } from './ui/Icons'
import { StatusDot, type DotKind } from './ui/StatusDot'

/** One session in the list, whichever agent it is with. */
export interface SessionEntry {
  /** what opens it: the kind of session and its own id */
  id: string
  title: string
  /** who answers in it */
  agent: string
  dot: DotKind
  pulse?: boolean
  /** where it stands, in a word or two */
  state: string
  /** nothing is happening in it: the list says when it was started instead of the state */
  settled: boolean
  /** when it was started, or last written into */
  at: number
  /** it waits on the person */
  waiting: boolean
  /** it can be removed from the list for good */
  removable?: boolean
}

export function ago(time: number): string {
  const minutes = Math.round((Date.now() - time) / 60_000)
  if (minutes < 1) return 'just now'
  if (minutes < 60) return `${minutes} min ago`
  const hours = Math.round(minutes / 60)
  if (hours < 24) return `${hours} h ago`
  const days = Math.round(hours / 24)
  return days === 1 ? 'yesterday' : `${days} days ago`
}

interface Props {
  entries: SessionEntry[]
  /** the id of the session on screen */
  current: string | null
  onOpen: (id: string) => void
  /** removes a session for good; rejects with the reason when it cannot be removed now */
  onRemove: (id: string) => Promise<void>
  onNew: () => void
  /** where the connection to the chosen agent stands */
  summary: Summary
  onSetup: () => void
  themeMode: ThemeMode
  onCycleTheme: () => void
  /** takes the sidebar out of sight */
  onHide: () => void
}

/**
 * The left side of the app: start a session, and every session there is, whichever agent it is
 * with. What the app is connected to sits at the bottom and opens the setup panel.
 */
export function Sidebar({ entries, current, onOpen, onRemove, onNew, summary, onSetup, themeMode, onCycleTheme, onHide }: Props) {
  /** the session the person asked to remove, until they say yes or no */
  const [asking, setAsking] = useState<string | null>(null)
  const [refused, setRefused] = useState<{ id: string; why: string } | null>(null)
  const remove = (id: string) => {
    setAsking(null)
    setRefused(null)
    onRemove(id).catch((error: unknown) => setRefused({ id, why: error instanceof Error ? error.message : String(error) }))
  }
  return (
    <nav aria-label="Sessions" className="flex h-full w-[17rem] shrink-0 flex-col border-r border-stroke-light bg-surface-secondary">
      <div className="flex h-13 shrink-0 items-center gap-2 pl-4 pr-2">
        <svg viewBox="0 0 100 100" width="20" height="20" className="shrink-0 text-accent" aria-hidden="true">
          <path d="M50 12 90 82H10z" fill="none" stroke="currentColor" strokeWidth="7" strokeLinejoin="round" opacity="0.45" />
          <circle cx="50" cy="58" r="10" fill="currentColor" />
        </svg>
        <span className="min-w-0 flex-1 truncate text-subheadline font-semibold tracking-tight text-primary">Triage Agent</span>
        <IconButton label="Hide the sidebar" onClick={onHide}>
          <Icon name="sidebar" size={17} />
        </IconButton>
      </div>

      <div className="px-2">
        <button
          type="button"
          onClick={onNew}
          aria-current={current === null ? 'page' : undefined}
          className={cx(
            'flex w-full items-center gap-2.5 rounded-md px-2.5 py-2 text-left text-sm font-medium text-primary transition-colors',
            current === null ? 'bg-surface shadow-sm' : 'hover:bg-stroke-light/70',
          )}
        >
          <Icon name="compose" size={16} className="shrink-0 text-secondary" />
          New session
        </button>
      </div>

      <div className="mt-4 flex items-center px-4.5 pb-1.5 text-caption font-semibold text-tertiary">Sessions</div>
      <ul className="min-h-0 flex-1 space-y-0.5 overflow-y-auto px-2 pb-3">
        {entries.length === 0 && <li className="px-2.5 py-2 text-caption text-tertiary">No sessions yet. Say what is wrong in the box and one starts.</li>}
        {entries.map((entry) => (
          <li key={entry.id} className="group relative">
            <button
              type="button"
              onClick={() => onOpen(entry.id)}
              aria-current={entry.id === current ? 'page' : undefined}
              className={cx(
                'flex w-full items-start gap-2 rounded-md px-2.5 py-2 text-left transition-colors',
                entry.id === current ? 'bg-surface shadow-sm' : 'hover:bg-stroke-light/70',
              )}
            >
              <span className="min-w-0 flex-1">
                <span className="block truncate text-footnote text-primary">{entry.title}</span>
                <span className="mt-0.5 flex items-center gap-1.5 text-caption2 text-tertiary">
                  {!entry.settled && <StatusDot kind={entry.dot} pulse={entry.pulse} className="h-1.5 w-1.5" />}
                  <span className={cx('truncate', entry.waiting && 'font-medium text-warning')}>
                    {entry.settled ? ago(entry.at) : entry.state} · {entry.agent}
                  </span>
                </span>
              </span>
              {entry.waiting && <span className="mt-1.5 h-2 w-2 shrink-0 rounded-full bg-accent" role="img" aria-label="Waiting for you" />}
            </button>
            {entry.removable && asking !== entry.id && (
              // out of the way until the row is pointed at or reached with the keyboard
              <button
                type="button"
                onClick={() => {
                  setRefused(null)
                  setAsking(entry.id)
                }}
                aria-label={`Remove the session "${entry.title}"`}
                title="Remove"
                className={cx(
                  'absolute right-1.5 top-1.5 flex h-6 w-6 items-center justify-center rounded-md text-tertiary opacity-0 transition-opacity',
                  'hover:text-primary focus-visible:opacity-100 group-hover:opacity-100',
                  entry.id === current ? 'bg-surface' : 'bg-surface-secondary',
                )}
              >
                <Icon name="close" size={12} />
              </button>
            )}
            {asking === entry.id && (
              <div className="flex items-center gap-2 px-2.5 pb-2 pt-0.5 text-caption2 text-secondary">
                <span className="min-w-0 flex-1">Remove it for good?</span>
                <button type="button" onClick={() => setAsking(null)} className="rounded px-1.5 py-0.5 font-medium hover:bg-stroke-light">
                  Keep
                </button>
                <button type="button" onClick={() => remove(entry.id)} className="rounded px-1.5 py-0.5 font-medium text-critical hover:bg-critical-tint">
                  Remove
                </button>
              </div>
            )}
            {refused?.id === entry.id && (
              <p role="alert" className="px-2.5 pb-2 text-caption2 text-critical">
                {refused.why}
              </p>
            )}
          </li>
        ))}
      </ul>

      <div className="flex shrink-0 items-center gap-1 border-t border-stroke-light p-2">
        <button
          type="button"
          onClick={onSetup}
          aria-haspopup="dialog"
          aria-label={`${summary.label}. Open setup and status`}
          title="Setup and status"
          className="flex min-w-0 flex-1 items-center gap-2 rounded-md px-2.5 py-2 text-caption text-secondary transition-colors hover:bg-stroke-light/70 hover:text-primary"
        >
          <StatusDot kind={summary.kind} pulse={summary.pulse} />
          <span className="min-w-0 flex-1 truncate text-left">{summary.label}</span>
          <Icon name="sliders" size={13} className="shrink-0 text-tertiary" />
        </button>
        <ThemeToggle mode={themeMode} onCycle={onCycleTheme} />
      </div>
    </nav>
  )
}
