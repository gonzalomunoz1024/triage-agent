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

  /** Reads the logins again. Resolves to what was found, or null when the app could not be asked. */
  const refresh = useCallback(async (): Promise<ClusterStatus | null> => {
    const mine = ++generation.current
    const current = () => mine === generation.current
    try {
      const quick = await api.clusters(false)
      if (!current()) return quick
      // keep login states already known while the slow check runs
      const known = (previous: ClusterStatus | null, name: string) => previous?.contexts.find((context) => context.name === name)?.login
      setClusters((previous) => ({
        ...quick,
        contexts: quick.contexts.map((context) => ({ ...context, login: known(previous, context.name) ?? context.login })),
        clusters: quick.clusters.map((cluster) => ({
          ...cluster,
          login: previous?.clusters.find((before) => before.server === cluster.server && before.name === cluster.name)?.login ?? cluster.login,
        })),
      }))
      if (!quick.ocAvailable || quick.contexts.length === 0) return quick
      setChecking(true)
      const checked = await api.clusters(true)
      if (current()) setClusters(checked)
      return checked
    } catch {
      /* the sidebar already reports an unreachable backend */
      return null
    } finally {
      if (current()) setChecking(false)
    }
  }, [])

  useEffect(() => {
    if (backendReachable) void refresh()
  }, [backendReachable, refresh])

  return { clusters, checking, refresh }
}
