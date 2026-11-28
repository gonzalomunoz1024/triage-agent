import { useCallback, useEffect, useState } from 'react'
import { api } from '../lib/api'
import type { Skills } from '../types/triage'

/**
 * The skills that can be attached to a message. They are files on disk, so they are read again
 * whenever the person opens the list: a skill written a moment ago is there.
 */
export function useSkills(backendReachable: boolean) {
  const [skills, setSkills] = useState<Skills | null>(null)

  const refresh = useCallback(async () => {
    try {
      setSkills(await api.skills())
    } catch {
      /* the sidebar already reports an unreachable backend */
    }
  }, [])

  useEffect(() => {
    if (backendReachable) void refresh()
  }, [backendReachable, refresh])

  return { skills, refresh }
}
