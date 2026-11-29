import type { LogPage, Signal, SignalDetail, SignalState, WatchBoard, WatchRequest, WatchView } from '../types/watch'

async function answer<T>(res: Response): Promise<T> {
  if (!res.ok) {
    // the backend answers errors as {"error": "..."}; fall back to the status line
    let message = `${res.status} ${res.statusText}`
    try {
      const body = (await res.json()) as { error?: string }
      if (body.error) message = body.error
    } catch {
      /* not JSON */
    }
    throw new Error(message)
  }
  return (res.status === 204 ? undefined : await res.json()) as T
}

const JSON_HEADERS = { 'Content-Type': 'application/json', Accept: 'application/json' }
const post = (path: string, body?: unknown) => fetch(path, { method: 'POST', headers: JSON_HEADERS, body: body === undefined ? undefined : JSON.stringify(body) })

// A list the backend had nothing to put in may not be there at all: nothing below is read as it arrives.
const wholeWatch = (watch: WatchView): WatchView => ({ ...watch, patterns: watch.patterns ?? [], pods: watch.pods ?? 0, unhealthy: watch.unhealthy ?? 0, open: watch.open ?? 0 })
const wholeSignal = (signal: Signal): Signal => ({ ...signal, samples: signal.samples ?? [], count: signal.count ?? 1, title: signal.title ?? '' })

/** Log monitoring: the namespaces the app watches and what it found in them. */
export const watchApi = {
  board: (): Promise<WatchBoard> =>
    fetch('/v1/watches', { headers: { Accept: 'application/json' } })
      .then((res) => answer<WatchBoard>(res))
      .then((board) => ({ ...board, watches: (board.watches ?? []).map(wholeWatch), signals: (board.signals ?? []).map(wholeSignal), attention: board.attention ?? 0 })),

  /** Starts a watch. Answers when it has looked once, which takes a few seconds. */
  add: (request: WatchRequest): Promise<WatchView> => post('/v1/watches', request).then((res) => answer<WatchView>(res)).then(wholeWatch),

  remove: (id: string): Promise<void> => fetch(`/v1/watches/${encodeURIComponent(id)}`, { method: 'DELETE', headers: { Accept: 'application/json' } }).then((res) => answer<void>(res)),

  pause: (id: string, paused: boolean): Promise<WatchView> =>
    post(`/v1/watches/${encodeURIComponent(id)}/pause`, { paused }).then((res) => answer<WatchView>(res)).then(wholeWatch),

  /** Looks now instead of at the next turn. Answers when the look has ended. */
  check: (id: string): Promise<WatchView> => post(`/v1/watches/${encodeURIComponent(id)}/check`).then((res) => answer<WatchView>(res)).then(wholeWatch),

  /** What the watch's pods logged after line `after`. */
  logs: (id: string, after: number, pod?: string): Promise<LogPage> =>
    fetch(`/v1/watches/${encodeURIComponent(id)}/logs?after=${after}${pod ? `&pod=${encodeURIComponent(pod)}` : ''}`, { headers: { Accept: 'application/json' } })
      .then((res) => answer<LogPage>(res))
      .then((page) => ({ lines: page.lines ?? [], last: page.last ?? 0, pods: page.pods ?? [] })),

  /** A signal with the message a session about it starts from. */
  signal: (id: string): Promise<SignalDetail> =>
    fetch(`/v1/signals/${encodeURIComponent(id)}`, { headers: { Accept: 'application/json' } })
      .then((res) => answer<SignalDetail>(res))
      .then((detail) => ({ ...detail, signal: wholeSignal(detail.signal), watch: wholeWatch(detail.watch), prompt: detail.prompt ?? '' })),

  mark: (id: string, state: SignalState, session?: string): Promise<Signal> =>
    post(`/v1/signals/${encodeURIComponent(id)}/state`, { state, session }).then((res) => answer<Signal>(res)).then(wholeSignal),
}
