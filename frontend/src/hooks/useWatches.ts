import { useCallback, useEffect, useState } from 'react'
import { watchApi } from '../lib/watchApi'
import type { SignalState, WatchBoard, WatchRequest } from '../types/watch'

/** How often the page asks for the board: closely while it is on screen, now and then for the badge. */
const ON_SCREEN_MS = 4_000
const IN_THE_BACKGROUND_MS = 20_000

/**
 * The watches and their signals. The app looks at the clusters by itself; this only reads what it
 * found, and passes on what the person does about it.
 */
export function useWatches(backendReachable: boolean, onScreen: boolean) {
  const [board, setBoard] = useState<WatchBoard | null>(null)

  const refresh = useCallback(async () => {
    try {
      setBoard(await watchApi.board())
    } catch {
      /* the sidebar already reports an unreachable backend */
    }
  }, [])

  useEffect(() => {
    if (!backendReachable) return
    void refresh()
    const timer = window.setInterval(() => void refresh(), onScreen ? ON_SCREEN_MS : IN_THE_BACKGROUND_MS)
    return () => window.clearInterval(timer)
  }, [backendReachable, onScreen, refresh])

  /** Each of these rejects with the reason, in words for the person, when the app refuses. */
  const add = useCallback(async (request: WatchRequest) => {
    try {
      return await watchApi.add(request)
    } finally {
      await refresh()
    }
  }, [refresh])
  const remove = useCallback((id: string) => watchApi.remove(id).finally(refresh), [refresh])
  const pause = useCallback((id: string, paused: boolean) => watchApi.pause(id, paused).finally(refresh), [refresh])
  const check = useCallback((id: string) => watchApi.check(id).finally(refresh), [refresh])
  const mark = useCallback((id: string, state: SignalState, session?: string) => watchApi.mark(id, state, session).finally(refresh), [refresh])

  return { board, refresh, add, remove, pause, check, mark }
}

export type WatchesState = ReturnType<typeof useWatches>
