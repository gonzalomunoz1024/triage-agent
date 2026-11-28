import { useEffect, useState } from 'react'
import { api } from '../lib/api'
import type { Toolset } from '../types/triage'

const REFRESH_MS = 15_000

/**
 * The toolsets the app can offer a model; the page uses the one called `all`, which holds every
 * tool. VS Code's tools come and go with the connected window, so the list is read again whenever
 * `bridgeKey` changes and every few seconds besides.
 */
export function useToolsets(backendReachable: boolean, bridgeKey: string) {
  const [toolsets, setToolsets] = useState<Toolset[]>([])

  useEffect(() => {
    if (!backendReachable) return
    let cancelled = false
    const load = () =>
      api
        .toolsets()
        .then((next) => {
          // keep the same array when nothing changed, so the page does not re-render for nothing
          if (!cancelled) setToolsets((current) => (JSON.stringify(current) === JSON.stringify(next) ? current : next))
        })
        .catch(() => undefined)
    void load()
    const timer = window.setInterval(() => void load(), REFRESH_MS)
    return () => {
      cancelled = true
      window.clearInterval(timer)
    }
  }, [backendReachable, bridgeKey])

  return toolsets
}
