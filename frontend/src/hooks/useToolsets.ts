import { useEffect, useState } from 'react'
import { api } from '../lib/api'
import type { Toolset } from '../types/triage'

/** The toolsets the app can offer a model. Loaded once; retried while the backend is away. */
export function useToolsets(backendReachable: boolean) {
  const [toolsets, setToolsets] = useState<Toolset[]>([])

  useEffect(() => {
    if (!backendReachable || toolsets.length > 0) return
    let cancelled = false
    api
      .toolsets()
      .then((next) => !cancelled && setToolsets(next))
      .catch(() => undefined)
    return () => {
      cancelled = true
    }
  }, [backendReachable, toolsets.length])

  return toolsets
}
