import type { DotKind } from '../ui/StatusDot'
import type { Severity, WatchView } from '../../types/watch'

/** What each kind of signal is called, the same words the session about it starts with. */
const KINDS: Record<string, string> = {
  crash_loop: 'Crash loop',
  oom_killed: 'Out of memory',
  image_pull: 'Image pull',
  config_error: 'Container cannot start',
  restarts: 'Restarts',
  probe_failed: 'Probe failing',
  event: 'Warning event',
  error: 'Log error',
  pattern: 'A pattern of yours',
}

export const kindLabel = (kind: string): string => KINDS[kind] ?? 'Signal'

export const SEVERITY: Record<Severity, { dot: DotKind; label: string }> = {
  critical: { dot: 'error', label: 'Critical' },
  warning: { dot: 'warning', label: 'Warning' },
  info: { dot: 'muted', label: 'Quiet' },
}

/** How long ago, down to the second: a watch looks every half minute, and "just now" would say nothing. */
export function since(iso: string | undefined): string {
  if (!iso) return 'not yet'
  const seconds = Math.max(0, Math.round((Date.now() - Date.parse(iso)) / 1000))
  if (seconds < 5) return 'just now'
  if (seconds < 90) return `${seconds} s ago`
  const minutes = Math.round(seconds / 60)
  if (minutes < 90) return `${minutes} min ago`
  const hours = Math.round(minutes / 60)
  if (hours < 36) return `${hours} h ago`
  return `${Math.round(hours / 24)} days ago`
}

/** A time of day; with `seconds` in the 24 hour form a log is read in, where every line has one. */
export function clock(iso: string | undefined, seconds = false): string {
  if (!iso) return ''
  const date = new Date(iso)
  const time = seconds
    ? date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
    : date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
  return date.toDateString() === new Date().toDateString() ? time : `${date.toLocaleDateString([], { month: 'short', day: 'numeric' })} ${time}`
}

export const where = (watch: WatchView): string => `${watch.namespace} on ${watch.cluster}`

/** How a watch stands, for its dot and the line under its name. */
export function standing(watch: WatchView): { dot: DotKind; pulse?: boolean; line: string; trouble: boolean } {
  switch (watch.state) {
    case 'paused':
      return { dot: 'muted', line: 'Paused. Nothing is looked at until you take it up again.', trouble: false }
    case 'starting':
      return { dot: 'muted', pulse: true, line: 'Looking for the first time…', trouble: false }
    case 'login_expired':
      return { dot: 'warning', line: watch.problem ?? 'Your login for this cluster has expired.', trouble: true }
    case 'failing':
      return { dot: 'error', line: watch.problem ?? 'The last look failed.', trouble: true }
    default: {
      if (watch.pods === 0) {
        return { dot: 'muted', line: `No pods found, looked ${since(watch.checkedAt)}. Check the namespace${watch.selector ? ' and the selector' : ''}.`, trouble: false }
      }
      const pods = `${watch.pods} ${watch.pods === 1 ? 'pod' : 'pods'}`
      const unwell = watch.unhealthy > 0 ? `, ${watch.unhealthy} not healthy` : ', all healthy'
      return { dot: watch.unhealthy > 0 ? 'warning' : 'ok', line: `${pods}${unwell} · looked ${since(watch.checkedAt)}`, trouble: false }
    }
  }
}
