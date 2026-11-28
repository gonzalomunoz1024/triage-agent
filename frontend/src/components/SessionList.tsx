import { isLive, waitingOnPerson } from '../lib/runs'
import type { Session } from '../types/triage'
import { Icon } from './ui/Icons'
import { StatusDot, type DotKind } from './ui/StatusDot'

function ago(time: number): string {
  const minutes = Math.round((Date.now() - time) / 60_000)
  if (minutes < 1) return 'just now'
  if (minutes < 60) return `${minutes} min ago`
  const hours = Math.round(minutes / 60)
  return hours < 24 ? `${hours} h ago` : `${Math.round(hours / 24)} d ago`
}

function state(session: Session): { kind: DotKind; pulse?: boolean; label: string } {
  const last = session.runs[session.runs.length - 1]
  if (!last) return { kind: 'muted', label: '' }
  if (waitingOnPerson(last) > 0) return { kind: 'warning', pulse: true, label: 'Waiting for you' }
  if (isLive(last)) return { kind: 'muted', pulse: true, label: 'Working' }
  if (last.state === 'error') {
    const stopped = last.events.some((event) => event.type === 'error' && event.code === 'cancelled')
    return stopped ? { kind: 'muted', label: 'Stopped' } : { kind: 'error', label: 'Failed' }
  }
  return last.events.some((event) => event.type === 'findings') ? { kind: 'ok', label: 'Findings' } : { kind: 'ok', label: 'Answered' }
}

/** The sessions of this page, newest first. Opening one shows it with a box to carry it on. */
export function SessionList({ sessions, onOpen }: { sessions: Session[]; onOpen: (key: string) => void }) {
  if (sessions.length === 0) return null
  return (
    <section aria-label="Sessions">
      <h2 className="px-1 text-footnote font-semibold uppercase tracking-wide text-tertiary">Sessions</h2>
      <ul className="mt-2 overflow-hidden rounded-lg border border-stroke-light bg-surface shadow-card">
        {sessions.map((session) => {
          const { kind, pulse, label } = state(session)
          const last = session.runs[session.runs.length - 1]
          return (
            <li key={session.key} className="border-b border-stroke-light last:border-b-0">
              <button
                onClick={() => onOpen(session.key)}
                className="flex w-full items-center gap-3 px-4 py-3 text-left transition-colors hover:bg-surface-tertiary"
              >
                <StatusDot kind={kind} pulse={pulse} className="shrink-0" />
                <span className="min-w-0 flex-1">
                  <span className="block truncate text-sm text-primary">{session.title}</span>
                  <span className="mt-0.5 block text-caption text-tertiary">
                    {label} · {last?.agent.label} · {session.runs.length} message{session.runs.length === 1 ? '' : 's'} · {ago(session.startedAt)}
                  </span>
                </span>
                <Icon name="arrow-right" size={14} className="shrink-0 text-tertiary" />
              </button>
            </li>
          )
        })}
      </ul>
    </section>
  )
}
