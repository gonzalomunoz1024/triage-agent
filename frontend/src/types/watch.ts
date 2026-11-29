/** Log monitoring, as the backend's watch slice sends it. */

export type WatchState = 'starting' | 'ok' | 'paused' | 'login_expired' | 'failing'

/** A namespace the app keeps an eye on, and how its last look went. */
export interface WatchView {
  id: string
  /** the cluster login its commands run with */
  context: string
  /** what the person calls that cluster */
  cluster: string
  namespace: string
  /** a label selector that narrows it to some workloads */
  selector?: string
  /** the person's own regular expressions: a log line that matches one is a signal */
  patterns: string[]
  paused: boolean
  createdAt: string
  state: WatchState
  /** why it is not fine, in a sentence */
  problem?: string
  checkedAt?: string
  pods: number
  unhealthy: number
  /** how many of its signals are open */
  open: number
}

export type Severity = 'critical' | 'warning' | 'info'
export type SignalState = 'open' | 'triaged' | 'dismissed'

/** One piece of trouble a watch found, however many times it has happened. */
export interface Signal {
  id: string
  watchId: string
  /** crash_loop, oom_killed, image_pull, config_error, restarts, probe_failed, event, error, pattern */
  kind: string
  severity: Severity
  title: string
  workload?: string
  pod?: string
  container?: string
  firstSeen: string
  lastSeen: string
  count: number
  /** a few lines of evidence */
  samples: string[]
  state: SignalState
  /** the session started from it: the id of its entry in the sidebar */
  session?: string
}

export interface WatchBoard {
  /** false when watching is switched off in the settings */
  enabled: boolean
  pollSeconds: number
  watches: WatchView[]
  /** open ones first, the loudest and latest at the top */
  signals: Signal[]
  /** how many signals are open and at least a warning */
  attention: number
}

export interface SignalDetail {
  signal: Signal
  watch: WatchView
  /** the message a session about it starts from */
  prompt: string
}

export interface LogLine {
  seq: number
  at?: string
  pod: string
  container?: string
  text: string
  /** it reads as an error, or belongs to one */
  error: boolean
}

export interface LogPage {
  lines: LogLine[]
  /** the number of the newest line the app holds; ask for the lines after it to get what comes next */
  last: number
  pods: string[]
}

export interface WatchRequest {
  context: string
  cluster: string
  namespace: string
  selector?: string
  patterns?: string[]
}
