import { useEffect, useState } from 'react'
import { cx } from '../../lib/cx'
import { took } from '../../lib/runs'
import type { DevinTriage } from '../../types/devin'
import { PlanCard } from '../PlanCard'
import { Spinner } from '../prompt/parts'
import { Icon } from '../ui/Icons'

interface Props {
  triage: DevinTriage
  /** something else is being asked of the app right now */
  busy: boolean
  /** asks Devin about the session now, without waiting for the next check */
  onCheck: () => void
}

/** The time, kept current once a second while something on screen counts in seconds. */
function useNow(running: boolean): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    if (!running) return
    setNow(Date.now())
    const timer = window.setInterval(() => setNow(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [running])
  return now
}

/** "12 s ago", for a moment that has passed. */
function ago(from: number, now: number): string {
  const ms = Math.max(0, now - from)
  return ms < 3000 ? 'just now' : `${took(ms)} ago`
}

/** When Devin took the session: from then on the time is Devin's, not the app's. */
function sessionStart(triage: DevinTriage): number {
  const started = triage.timeline.find((entry) => entry.kind === 'step' && entry.text.startsWith('Devin session started'))
  return Date.parse(started?.at ?? triage.createdAt)
}

/**
 * The session while Devin has it: its plan, what it is doing now, a link to watch it in Devin, and
 * when the app last asked. Devin's API has no feed of a session's steps, so the app asks every few
 * seconds and this shows that it does.
 */
export function DevinLive({ triage, busy, onCheck }: Props) {
  const session = triage.session
  const working = triage.stage === 'STARTING' || triage.stage === 'RUNNING'
  const followed = working || triage.stage === 'NEEDS_YOU'
  const now = useNow(followed)
  if (!session || !followed) return null

  const watch = triage.watch
  const progress = triage.progress
  const checked = watch?.checkedAt ? Date.parse(watch.checkedAt) : null
  const changed = watch?.changedAt ? Date.parse(watch.changedAt) : null
  const next = watch?.nextCheckAt ? Date.parse(watch.nextCheckAt) : null
  const wait = next === null ? null : Math.ceil((next - now) / 1000)
  const asked = (triage.requests ?? []).some((request) => request.status === 'PENDING')
  // while it waits, the server says for what; while it works, Devin's own words say what it is doing
  const headline = !working ? (triage.stageNote ?? 'Devin is waiting for you') : triage.stage === 'STARTING' ? 'Devin is starting' : 'Devin is working'
  const doing = working
    ? progress?.now
    : asked
      ? undefined // the request itself has the buttons
      : session.statusDetail === 'waiting_for_approval'
        ? 'Open the session in Devin to approve it.'
        : 'Answer in the box below.'

  return (
    <section aria-label="Devin session" className="space-y-3">
      {progress && progress.steps.length > 0 && <PlanCard plan={{ steps: progress.steps }} live={working} />}

      <div className={cx('rounded-lg border px-4 py-3', working ? 'border-stroke-light' : 'border-transparent bg-accent-tint')}>
        <div className="flex flex-wrap items-start gap-x-4 gap-y-2">
          <div className="min-w-0 flex-1 basis-64">
            <p className="flex items-center gap-2 text-sm font-medium text-primary">
              {working ? <Spinner size={12} /> : <Icon name="question" size={14} className="shrink-0 text-accent" />}
              {headline}
            </p>
            {doing && doing !== headline && <p className="mt-1 break-words text-footnote text-secondary">{doing}</p>}
            {working && !progress && (
              <p className="mt-1 text-caption text-tertiary">
                Devin has not shared a plan yet. Its messages appear above as they come, and every step it takes is in the session in Devin.
              </p>
            )}
          </div>
          {session.url && (
            <a
              href={session.url}
              target="_blank"
              rel="noreferrer"
              className="inline-flex shrink-0 items-center gap-1.5 rounded-full bg-accent px-3.5 py-1.5 text-caption font-medium text-white transition hover:brightness-110"
            >
              Open the session in Devin
              <Icon name="external" size={12} />
            </a>
          )}
        </div>

        {watch?.problem && (
          <p role="status" className="mt-2 flex items-start gap-2 text-caption text-warning">
            <Icon name="warning" size={12} className="mt-px shrink-0" />
            <span className="min-w-0 break-words">The last check did not get through: {watch.problem} The session keeps running in Devin.</span>
          </p>
        )}

        <p className="mt-2 flex flex-wrap items-center gap-x-1.5 gap-y-1 text-caption tabular-nums text-tertiary" aria-label="How the session is followed">
          <span>{took(now - sessionStart(triage))} in</span>
          {session.acusConsumed > 0 && <span>· {session.acusConsumed.toFixed(1)} ACUs</span>}
          {checked !== null ? <span>· checked {ago(checked, now)}</span> : <span>· not checked yet</span>}
          {changed !== null && checked !== null && checked - changed > 20_000 && <span>· nothing new for {took(now - changed)}</span>}
          {wait !== null && <span>· {wait > 0 ? `next check in ${wait} s` : 'checking…'}</span>}
          <button
            type="button"
            disabled={busy}
            onClick={onCheck}
            className="rounded-sm text-accent underline-offset-2 hover:underline disabled:cursor-default disabled:opacity-50 disabled:hover:no-underline"
          >
            Check now
          </button>
        </p>
      </div>
    </section>
  )
}
