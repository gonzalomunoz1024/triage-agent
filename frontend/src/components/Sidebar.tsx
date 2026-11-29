import { useEffect, useRef, useState } from 'react'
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
  /** log monitoring: whether its page is the one on screen, and how many signals want a look */
  monitoring: { active: boolean; attention: number; onOpen: () => void }
}

/** The keys that start a new session from anywhere in the app, as this machine writes them. */
export const NEW_SESSION_KEYS = typeof navigator !== 'undefined' && /Mac|iPhone|iPad/.test(navigator.platform) ? '⇧⌘O' : 'Ctrl+Shift+O'

const ROW = 'rounded-sm transition-colors'

/**
 * The left side of the app: start a session, and every session there is, whichever agent it is
 * with. What the app is connected to sits at the bottom and opens the setup panel.
 */
export function Sidebar({ entries, current, onOpen, onRemove, onNew, summary, onSetup, themeMode, onCycleTheme, onHide, monitoring }: Props) {
  /** the session the person asked to remove, until they say yes or no */
  const [asking, setAsking] = useState<string | null>(null)
  const [refused, setRefused] = useState<{ id: string; why: string } | null>(null)
  /** what the list is narrowed to; null while the search field is closed */
  const [query, setQuery] = useState<string | null>(null)
  const search = useRef<HTMLInputElement>(null)
  useEffect(() => {
    if (query === '') search.current?.focus({ preventScroll: true })
  }, [query])
  const wanted = (query ?? '').trim().toLowerCase()
  const shown = wanted ? entries.filter((entry) => `${entry.title} ${entry.agent} ${entry.state}`.toLowerCase().includes(wanted)) : entries
  const remove = (id: string) => {
    setAsking(null)
    setRefused(null)
    onRemove(id).catch((error: unknown) => setRefused({ id, why: error instanceof Error ? error.message : String(error) }))
  }
  return (
    <nav aria-label="Sessions" className="flex h-full w-[17rem] shrink-0 flex-col border-r border-stroke-light bg-surface-secondary">
      <div className="flex h-13 shrink-0 items-center gap-0.5 pl-4 pr-2">
        <svg viewBox="0 0 100 100" width="18" height="18" className="shrink-0 text-accent" aria-hidden="true">
          <path d="M50 12 90 82H10z" fill="none" stroke="currentColor" strokeWidth="7" strokeLinejoin="round" opacity="0.45" />
          <circle cx="50" cy="58" r="10" fill="currentColor" />
        </svg>
        <span className="ml-2 min-w-0 flex-1 truncate text-footnote font-semibold tracking-tight text-primary">Triage Agent</span>
        <IconButton
          label={query === null ? 'Search the sessions' : 'Close the search'}
          aria-expanded={query !== null}
          onClick={() => setQuery(query === null ? '' : null)}
          className={query !== null ? 'bg-rail-active text-primary' : undefined}
        >
          <Icon name="search" size={15} />
        </IconButton>
        <IconButton label="Hide the sidebar" onClick={onHide}>
          <Icon name="sidebar" size={16} />
        </IconButton>
      </div>

      <div className="px-2">
        <button
          type="button"
          onClick={onNew}
          aria-current={current === null && !monitoring.active ? 'page' : undefined}
          aria-keyshortcuts="Meta+Shift+O Control+Shift+O"
          className={cx(
            ROW,
            'flex h-8 w-full items-center gap-2 px-2 text-left text-footnote text-primary',
            current === null && !monitoring.active ? 'bg-rail-active font-medium' : 'hover:bg-rail-hover',
          )}
        >
          <Icon name="plus" size={15} className="shrink-0 text-secondary" />
          <span className="min-w-0 flex-1 truncate">New session</span>
          <kbd className="shrink-0 font-sans text-caption2 font-normal tracking-wide text-tertiary">{NEW_SESSION_KEYS}</kbd>
        </button>
        <button
          type="button"
          onClick={monitoring.onOpen}
          aria-current={monitoring.active ? 'page' : undefined}
          className={cx(
            ROW,
            'mt-0.5 flex h-8 w-full items-center gap-2 px-2 text-left text-footnote text-primary',
            monitoring.active ? 'bg-rail-active font-medium' : 'hover:bg-rail-hover',
          )}
        >
          <Icon name="activity" size={15} className="shrink-0 text-secondary" />
          <span className="min-w-0 flex-1 truncate">Monitoring</span>
          {monitoring.attention > 0 && (
            <span
              className="flex h-[18px] min-w-[18px] shrink-0 items-center justify-center rounded-full bg-warning px-1.5 text-caption2 font-semibold tabular-nums text-white"
              aria-label={monitoring.attention === 1 ? '1 signal wants a look' : `${monitoring.attention} signals want a look`}
            >
              {monitoring.attention > 99 ? '99+' : monitoring.attention}
            </span>
          )}
        </button>
      </div>

      {query !== null && (
        <div className="px-2 pt-1.5">
          <label className="flex h-8 items-center gap-2 rounded-sm bg-surface px-2 ring-1 ring-stroke-light focus-within:ring-accent">
            <Icon name="search" size={13} className="shrink-0 text-tertiary" />
            <input
              ref={search}
              type="search"
              value={query}
              onChange={(event) => setQuery(event.target.value)}
              onKeyDown={(event) => event.key === 'Escape' && setQuery(null)}
              placeholder="Search sessions"
              aria-label="Search sessions"
              className="min-w-0 flex-1 bg-transparent text-footnote text-primary outline-none placeholder:text-tertiary [&::-webkit-search-cancel-button]:hidden"
            />
          </label>
        </div>
      )}

      <div className="mt-5 flex h-6 shrink-0 items-center px-4 text-footnote font-medium text-primary">
        <span className="min-w-0 flex-1">Sessions</span>
        {entries.length > 0 && <span className="text-caption2 font-normal tabular-nums text-tertiary">{wanted ? `${shown.length} of ${entries.length}` : entries.length}</span>}
      </div>
      {entries.length > 0 && (
        <div className="flex h-7 shrink-0 items-center gap-1.5 px-4 text-caption text-tertiary">
          <Icon name="clock" size={13} className="shrink-0" />
          {wanted ? 'Found' : 'Recent'}
        </div>
      )}
      <ul className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-2 pb-3">
        {entries.length === 0 && <li className="px-2 py-1.5 text-caption text-tertiary">No sessions yet. Say what is wrong in the box and one starts.</li>}
        {entries.length > 0 && shown.length === 0 && <li className="px-2 py-1.5 text-caption text-tertiary">No session matches “{query?.trim()}”.</li>}
        {shown.map((entry) => (
          <li key={entry.id} className="group relative">
            <button
              type="button"
              onClick={() => onOpen(entry.id)}
              aria-current={entry.id === current ? 'page' : undefined}
              title={entry.title}
              className={cx(ROW, 'flex w-full items-center gap-2 py-1.5 pl-3 pr-2 text-left', entry.id === current ? 'bg-rail-active' : 'hover:bg-rail-hover')}
            >
              <span className="min-w-0 flex-1">
                <span className={cx('block truncate text-footnote text-primary', entry.id === current && 'font-medium')}>{entry.title}</span>
                <span className="flex items-center gap-1.5 text-caption2 text-tertiary">
                  {!entry.settled && <StatusDot kind={entry.dot} pulse={entry.pulse} className="h-1.5 w-1.5" />}
                  <span className="truncate">
                    <span className={cx(entry.waiting && 'font-medium text-warning')}>{entry.settled ? ago(entry.at) : entry.state}</span> · {entry.agent}
                  </span>
                </span>
              </span>
              {entry.waiting && <span className="h-2 w-2 shrink-0 rounded-full bg-accent" role="img" aria-label="Waiting for you" />}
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
                  'absolute right-1.5 top-1/2 flex h-6 w-6 -translate-y-1/2 items-center justify-center rounded-sm text-tertiary opacity-0 transition-opacity',
                  'hover:text-primary focus-visible:opacity-100 group-hover:opacity-100',
                  entry.id === current ? 'bg-rail-active' : 'bg-rail-hover',
                )}
              >
                <Icon name="close" size={12} />
              </button>
            )}
            {asking === entry.id && (
              <div className="flex items-center gap-2 pb-1.5 pl-3 pr-2 pt-0.5 text-caption2 text-secondary">
                <span className="min-w-0 flex-1">Remove it for good?</span>
                <button type="button" onClick={() => setAsking(null)} className="rounded-sm px-1.5 py-0.5 font-medium hover:bg-rail-active">
                  Keep
                </button>
                <button type="button" onClick={() => remove(entry.id)} className="rounded-sm px-1.5 py-0.5 font-medium text-critical hover:bg-critical-tint">
                  Remove
                </button>
              </div>
            )}
            {refused?.id === entry.id && (
              <p role="alert" className="pb-1.5 pl-3 pr-2 text-caption2 text-critical">
                {refused.why}
              </p>
            )}
          </li>
        ))}
      </ul>

      <div className="flex shrink-0 items-center gap-0.5 border-t border-stroke-light px-2 py-1.5">
        <button
          type="button"
          onClick={onSetup}
          aria-haspopup="dialog"
          aria-label={`${summary.label}. Open setup and status`}
          title="Setup and status"
          className={cx(ROW, 'flex h-8 min-w-0 flex-1 items-center gap-2 px-2 text-caption text-secondary hover:bg-rail-hover hover:text-primary')}
        >
          <StatusDot kind={summary.kind} pulse={summary.pulse} />
          <span className="min-w-0 flex-1 truncate text-left">{summary.label}</span>
          <Icon name="sliders" size={14} className="shrink-0 text-tertiary" />
        </button>
        <ThemeToggle mode={themeMode} onCycle={onCycleTheme} />
      </div>
    </nav>
  )
}
