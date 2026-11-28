import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../lib/api'
import type { ClusterStatus } from '../types/triage'

/**
 * What the app can see of the person's oc setup. The list of logins arrives at once; whether each
 * login still works is checked afterwards, because that asks every cluster and takes a few seconds.
 */
export function useClusters(backendReachable: boolean) {
  const [clusters, setClusters] = useState<ClusterStatus | null>(null)
  const [checking, setChecking] = useState(false)
  const generation = useRef(0)

  const refresh = useCallback(async () => {
    const mine = ++generation.current
    const current = () => mine === generation.current
    try {
      const quick = await api.clusters(false)
      if (!current()) return
      // keep login states already known while the slow check runs
      setClusters((previous) => ({
        ...quick,
        contexts: quick.contexts.map((context) => ({
          ...context,
          login: previous?.contexts.find((known) => known.name === context.name)?.login ?? context.login,
        })),
      }))
      if (!quick.ocAvailable || quick.contexts.length === 0) return
      setChecking(true)
      const checked = await api.clusters(true)
      if (current()) setClusters(checked)
    } catch {
      /* the header already reports an unreachable backend */
    } finally {
      if (current()) setChecking(false)
    }
  }, [])

  useEffect(() => {
    if (backendReachable) void refresh()
  }, [backendReachable, refresh])

  return { clusters, checking, refresh }
}
