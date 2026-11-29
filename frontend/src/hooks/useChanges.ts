import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../lib/api'
import type { WorkspaceChanges } from '../types/changes'

/** How long the page waits after something happened before it asks git: a burst of tool results is one question. */
const SETTLE_MS = 400

interface Wanted {
  repos: string[]
  diffs: boolean
}

const same = (a: Wanted, b: Wanted) => a.diffs === b.diffs && a.repos.join('\n') === b.repos.join('\n')

export interface Changes {
  /** the last answer; null until the first one arrived */
  changes: WorkspaceChanges | null
  /** that answer carries the changes themselves, not only which files changed */
  withDiffs: boolean
  loading: boolean
  /** why the last question got no answer; cleared by the next answer */
  problem: { unreachable: boolean; message: string } | null
  /** ask again now */
  refresh: () => void
}

/**
 * What is uncommitted in the repositories of one session. It is asked for when the session opens,
 * when what is asked changes (the pane opens, another repository joins), a moment after `done`
 * changes, and on request. One question is out at a time, and an answer to a question that is no
 * longer the one being asked is dropped.
 *
 * @param repos folder names of the repositories, in the order they are shown
 * @param done  changes whenever the agent did something that may have changed a file
 * @param diffs the changes themselves are on screen; without it only the list is asked for
 */
export function useChanges(repos: string[], done: number, diffs: boolean): Changes {
  const [answer, setAnswer] = useState<{ changes: WorkspaceChanges | null; withDiffs: boolean }>({ changes: null, withDiffs: false })
  const [loading, setLoading] = useState(false)
  const [problem, setProblem] = useState<Changes['problem']>(null)
  const wanted = useRef<Wanted>({ repos, diffs })
  const asking = useRef(false)
  const again = useRef(false)
  const alive = useRef(true)
  useEffect(() => {
    alive.current = true
    return () => {
      alive.current = false
    }
  }, [])

  const ask = useCallback(async () => {
    if (asking.current) {
      // the one that is out answers an older question: ask once more when it is back
      again.current = true
      return
    }
    asking.current = true
    setLoading(true)
    try {
      do {
        again.current = false
        const want = wanted.current
        if (want.repos.length === 0) {
          setAnswer({ changes: { repos: [] }, withDiffs: true })
          setProblem(null)
          continue
        }
        try {
          const changes = await api.changes(want.repos, want.diffs)
          if (!alive.current) return
          if (same(want, wanted.current)) {
            setAnswer({ changes, withDiffs: want.diffs })
            setProblem(null)
          } else {
            // what is asked changed while this was out: its answer is about something else
            again.current = true
          }
        } catch (failure) {
          if (!alive.current) return
          // fetch itself fails with a TypeError when nothing answers; the app answers errors in words
          setProblem({ unreachable: failure instanceof TypeError, message: failure instanceof Error ? failure.message : String(failure) })
        }
      } while (again.current && alive.current)
    } finally {
      asking.current = false
      if (alive.current) setLoading(false)
    }
  }, [])

  const key = repos.join('\n')
  const asked = useRef<{ key: string; diffs: boolean } | null>(null)
  useEffect(() => {
    wanted.current = { repos: key ? key.split('\n') : [], diffs }
    // a different question is asked at once; the same one again waits for the work to settle
    const changed = !asked.current || asked.current.key !== key || asked.current.diffs !== diffs
    asked.current = { key, diffs }
    const timer = window.setTimeout(() => void ask(), changed ? 0 : SETTLE_MS)
    return () => window.clearTimeout(timer)
  }, [key, diffs, done, ask])

  const refresh = useCallback(() => void ask(), [ask])
  return { changes: answer.changes, withDiffs: answer.withDiffs, loading, problem, refresh }
}
