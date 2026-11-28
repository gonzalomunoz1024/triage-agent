import { useEffect, useState } from 'react'
import { api } from '../lib/api'
import type { BridgeStatus } from '../types/triage'

const POLL_MS = 2000

/**
 * Polls the backend for the VS Code side's state. `unreachable` means the backend itself did not
 * answer, which is a different problem from the extension not being connected.
 */
export function useBridgeStatus() {
  const [status, setStatus] = useState<BridgeStatus | null>(null)
  const [unreachable, setUnreachable] = useState(false)

  useEffect(() => {
    let cancelled = false
    const poll = async () => {
      try {
        const next = await api.status()
        if (cancelled) return
        setStatus(next)
        setUnreachable(false)
      } catch {
        if (cancelled) return
        setStatus(null)
        setUnreachable(true)
      }
    }
    void poll()
    const timer = window.setInterval(poll, POLL_MS)
    return () => {
      cancelled = true
      window.clearInterval(timer)
    }
  }, [])

  return { status, unreachable }
}
