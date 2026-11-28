import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../lib/api'
import type { AgentInfo, Picks, PromptEvent, PromptRequest, Run, Session } from '../types/triage'

const isTerminal = (event: PromptEvent) => event.type === 'done' || event.type === 'error'

const TITLE_CHARS = 80

const NO_PICKS: Picks = { repos: [], clusters: [] }

function titleOf(prompt: string): string {
  const line = prompt.trim().split('\n')[0].trim()
  return line.length <= TITLE_CHARS ? line : `${line.slice(0, TITLE_CHARS - 1)}…`
}

/**
 * The sessions started from this page, newest first. Each is a conversation: a prompt sent into
 * one is answered by a model that is given everything said in it before.
 */
export function useSessions() {
  const [sessions, setSessions] = useState<Session[]>([])
  const [currentKey, setCurrentKey] = useState<string | null>(null)
  const stops = useRef(new Map<string, () => void>())
  /** The server's id for each session, known once its first prompt was accepted. */
  const conversations = useRef(new Map<string, string>())

  useEffect(() => {
    const active = stops.current
    return () => active.forEach((stop) => stop())
  }, [])

  const update = useCallback((sessionKey: string, runKey: string, change: (run: Run) => Run) => {
    setSessions((all) =>
      all.map((session) =>
        session.key === sessionKey ? { ...session, runs: session.runs.map((run) => (run.key === runKey ? change(run) : run)) } : session,
      ),
    )
  }, [])

  const append = useCallback(
    (sessionKey: string, runKey: string, event: PromptEvent) => {
      update(sessionKey, runKey, (run) => {
        // a late frame after the run already ended is ignored
        if (run.state === 'done' || run.state === 'error') return run
        const state = event.type === 'done' ? 'done' : event.type === 'error' ? 'error' : run.state
        return { ...run, events: [...run.events, event], times: [...run.times, Date.now()], state }
      })
    },
    [update],
  )

  /**
   * Sends a prompt: into the session `sessionKey`, or as the start of a new one, which is then
   * the one on screen. A new session takes `picks` with it; a session that exists keeps its own.
   */
  const send = useCallback(
    async (
      prompt: Omit<PromptRequest, 'agent' | 'conversation' | 'repos' | 'clusters'>,
      agent: AgentInfo,
      testMode: boolean,
      sessionKey?: string,
      picks: Picks = NO_PICKS,
    ) => {
      const key = sessionKey ?? crypto.randomUUID()
      const runKey = crypto.randomUUID()
      const request: PromptRequest = { ...prompt, agent: agent.id, conversation: conversations.current.get(key) }
      if (!sessionKey) {
        // the session is told once what it is about; the app keeps it for the messages that follow
        if (picks.repos.length > 0) request.repos = picks.repos.map((repo) => repo.name)
        if (picks.clusters.length > 0) request.clusters = picks.clusters.map((cluster) => cluster.context)
      }
      const run: Run = { key: runKey, request, agent: { id: agent.id, label: agent.label }, events: [], times: [], state: 'sending', testMode, startedAt: Date.now() }
      setSessions((all) =>
        all.some((session) => session.key === key)
          ? all.map((session) => (session.key === key ? { ...session, runs: [...session.runs, run] } : session))
          : [{ key, title: titleOf(prompt.prompt), runs: [run], startedAt: Date.now(), picks }, ...all],
      )
      setCurrentKey(key)
      try {
        const accepted = await api.submit(request)
        conversations.current.set(key, accepted.conversation)
        update(key, runKey, (current) => ({ ...current, serverId: accepted.id, state: 'streaming' }))
        const stop = api.follow(
          accepted.id,
          (event) => {
            append(key, runKey, event)
            if (isTerminal(event)) stops.current.delete(runKey)
          },
          () => {
            stops.current.delete(runKey)
            // the socket closing before a final event means the app went away mid-answer
            append(key, runKey, { type: 'error', code: 'connection_lost', message: 'Lost the connection to the app before the answer finished.' })
          },
        )
        stops.current.set(runKey, stop)
      } catch (error) {
        append(key, runKey, {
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

  /** The person's answer to something the model asked them. */
  const answer = useCallback((run: Run, callId: string, text: string) => {
    if (run.serverId) void api.answer(run.serverId, callId, text).catch(() => undefined)
  }, [])

  const current = sessions.find((session) => session.key === currentKey) ?? null
  return { sessions, current, open: setCurrentKey, send, cancel, decide, answer }
}
