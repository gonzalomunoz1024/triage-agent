import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../lib/api'
import type { AgentInfo, PromptEvent, PromptRequest, Run } from '../types/triage'

const isTerminal = (event: PromptEvent) => event.type === 'done' || event.type === 'error'

/** The prompts sent from this page, newest first, each filling in as its events stream back. */
export function usePromptRuns() {
  const [runs, setRuns] = useState<Run[]>([])
  const stops = useRef(new Map<string, () => void>())

  useEffect(() => {
    const active = stops.current
    return () => active.forEach((stop) => stop())
  }, [])

  const update = useCallback((key: string, change: (run: Run) => Run) => {
    setRuns((all) => all.map((run) => (run.key === key ? change(run) : run)))
  }, [])

  const append = useCallback(
    (key: string, event: PromptEvent) => {
      update(key, (run) => {
        // a late frame after the run already ended is ignored
        if (run.state === 'done' || run.state === 'error') return run
        const state = event.type === 'done' ? 'done' : event.type === 'error' ? 'error' : run.state
        return { ...run, events: [...run.events, event], state }
      })
    },
    [update],
  )

  const send = useCallback(
    async (prompt: Omit<PromptRequest, 'agent'>, agent: AgentInfo, testMode: boolean) => {
      const key = crypto.randomUUID()
      const request: PromptRequest = { ...prompt, agent: agent.id }
      setRuns((all) => [
        { key, request, agent: { id: agent.id, label: agent.label }, events: [], state: 'sending', testMode, startedAt: Date.now() },
        ...all,
      ])
      try {
        const { id } = await api.submit(request)
        update(key, (run) => ({ ...run, serverId: id, state: 'streaming' }))
        const stop = api.follow(
          id,
          (event) => {
            append(key, event)
            if (isTerminal(event)) stops.current.delete(key)
          },
          () => {
            stops.current.delete(key)
            // the socket closing before a final event means the app went away mid-answer
            append(key, { type: 'error', code: 'connection_lost', message: 'Lost the connection to the app before the answer finished.' })
          },
        )
        stops.current.set(key, stop)
      } catch (error) {
        append(key, {
          type: 'error',
          code: 'request_failed',
          message: error instanceof Error ? error.message : String(error),
        })
      }
    },
    [append, update],
  )

  const cancel = useCallback((run: Run) => {
    if (run.serverId) void api.cancel(run.serverId)
  }, [])

  /** The person's answer to an approval request. A question that is already settled is left alone. */
  const decide = useCallback((run: Run, callId: string, approve: boolean) => {
    if (run.serverId) void api.decide(run.serverId, callId, approve).catch(() => undefined)
  }, [])

  return { runs, send, cancel, decide }
}

/** Call ids of the tool calls in this run that are waiting for the person right now. */
export function pendingApprovals(run: Run): string[] {
  if (run.state !== 'sending' && run.state !== 'streaming') return []
  const settled = new Set<string>()
  for (const event of run.events) {
    if (event.type === 'approval_resolved' || event.type === 'tool_result') settled.add(event.callId)
  }
  return run.events.flatMap((event) => (event.type === 'approval_requested' && !settled.has(event.callId) ? [event.callId] : []))
}

export const answerText = (run: Run): string =>
  run.events.map((event) => (event.type === 'chunk' ? event.text : '')).join('')
