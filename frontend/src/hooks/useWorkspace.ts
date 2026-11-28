import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../lib/api'
import type { RepoResult, WorkspaceStatus } from '../types/triage'

/** What the panel is waiting on: a clone or reuse by reference, or an update of one repository. */
export interface WorkspaceTask {
  kind: 'add' | 'update'
  /** what was typed, or the repository's name */
  target: string
}

/**
 * The folder the app keeps repositories in. It is read when the page opens and whenever
 * `refreshKey` changes, which the page ties to finished prompts, because a prompt may have cloned
 * or updated something.
 */
export function useWorkspace(backendReachable: boolean, refreshKey: number) {
  const [workspace, setWorkspace] = useState<WorkspaceStatus | null>(null)
  const [task, setTask] = useState<WorkspaceTask | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [last, setLast] = useState<RepoResult | null>(null)
  const busy = useRef(false)

  const refresh = useCallback(async () => {
    try {
      setWorkspace(await api.workspace())
    } catch {
      /* the sidebar already reports an unreachable backend */
    }
  }, [])

  useEffect(() => {
    if (backendReachable) void refresh()
  }, [backendReachable, refreshKey, refresh])

  const run = useCallback(
    async (next: WorkspaceTask, request: { repo: string; update?: boolean }): Promise<boolean> => {
      if (busy.current) return false
      busy.current = true
      setTask(next)
      setError(null)
      setLast(null)
      try {
        setLast(await api.useRepo(request))
        return true
      } catch (failure) {
        setError(failure instanceof Error ? failure.message : String(failure))
        return false
      } finally {
        // the list is read again before the panel is released, so what was typed meanwhile is
        // never cleared by a request that had already finished
        await refresh()
        busy.current = false
        setTask(null)
      }
    },
    [refresh],
  )

  /** Clones the repository, or reuses it when it is already there. Resolves to whether it worked. */
  const add = useCallback((repo: string) => run({ kind: 'add', target: repo }, { repo }), [run])
  /** Fetches and fast-forwards one repository that is already in the workspace. */
  const update = useCallback((name: string) => run({ kind: 'update', target: name }, { repo: name, update: true }), [run])

  /** Drops the last message once the person moves on. */
  const dismiss = useCallback(() => {
    setError(null)
    setLast(null)
  }, [])

  return { workspace, task, error, last, refresh, add, update, dismiss }
}
