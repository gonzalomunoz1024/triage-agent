import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { api } from '../lib/api'
import { whole } from '../lib/runs'
import type { AgentInfo, Picks, PromptEvent, PromptRequest, Run, SavedTurn, Session, SessionSummary } from '../types/triage'

const isTerminal = (event: PromptEvent) => event.type === 'done' || event.type === 'error'

const TITLE_CHARS = 80

const NO_PICKS: Picks = { repos: [], clusters: [] }

function titleOf(prompt: string): string {
  const line = prompt.trim().split('\n')[0].trim()
  return line.length <= TITLE_CHARS ? line : `${line.slice(0, TITLE_CHARS - 1)}…`
}

/** What a kept session was started on. The app keeps names only, so that is what there is to show. */
function picksOf(summary: SessionSummary): Picks {
  return {
    repos: summary.repos.map((name) => ({ name })),
    clusters: summary.clusters.map((context) => ({ context, name: context })),
  }
}

/** A prompt as the app kept it, in the shape the page shows one. */
function runOf(turn: SavedTurn, live: boolean): Run {
  const events = (turn.events ?? []).map(whole)
  const times = turn.times ?? []
  const last = events[events.length - 1]
  return {
    key: turn.id,
    serverId: turn.id,
    request: { prompt: turn.prompt, agent: turn.agent, modelId: turn.modelId, structured: turn.structured, autoRun: turn.autoRun, skills: turn.skills },
    // a session kept before pictures could be attached has none
    images: (turn.images ?? []).map((image) => ({ name: image.name, src: api.uploadUrl(image.path), path: image.path })),
    agent: { id: turn.agent, label: turn.agentLabel },
    // the prompt being answered is followed from its first event, so it starts empty here
    events: live ? [] : events,
    times: live || times.length !== events.length ? [] : times,
    state: live ? 'streaming' : last?.type === 'error' ? 'error' : 'done',
    testMode: turn.testMode,
    startedAt: Date.parse(turn.started),
  }
}

/**
 * The sessions with the agents in VS Code, newest first. Each is a conversation: a prompt sent
 * into one is answered by a model that is given everything said in it before.
 *
 * The app keeps them, so the ones from before a reload or a restart are listed too (`kept`), and
 * one of those is read back when it is opened.
 *
 * @param enabled the app can be reached
 */
export function useSessions(enabled: boolean) {
  const [sessions, setSessions] = useState<Session[]>([])
  const [listed, setListed] = useState<SessionSummary[]>([])
  const [currentKey, setCurrentKey] = useState<string | null>(null)
  const stops = useRef(new Map<string, () => void>())
  /** The server's id for each session, known once its first prompt was accepted. */
  const conversations = useRef(new Map<string, string>())
  const latest = useRef({ sessions, listed })
  latest.current = { sessions, listed }

  useEffect(() => {
    const active = stops.current
    return () => active.forEach((stop) => stop())
  }, [])

  const refresh = useCallback(async () => {
    try {
      setListed((await api.sessions()).sessions)
    } catch {
      /* the list stays as it was; the next look may work */
    }
  }, [])

  // read when the app is first reached, when a prompt ends, and when the person comes back to the tab
  const settled = sessions.reduce((count, session) => count + session.runs.filter((run) => run.state === 'done' || run.state === 'error').length, 0)
  useEffect(() => {
    if (enabled) void refresh()
  }, [enabled, settled, refresh])
  useEffect(() => {
    if (!enabled) return
    const look = () => document.visibilityState === 'visible' && void refresh()
    document.addEventListener('visibilitychange', look)
    window.addEventListener('focus', look)
    return () => {
      document.removeEventListener('visibilitychange', look)
      window.removeEventListener('focus', look)
    }
  }, [enabled, refresh])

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

  /** Shows what the app sends for one prompt as it comes, from the prompt's first event on. */
  const follow = useCallback(
    (sessionKey: string, runKey: string, serverId: string) => {
      const stop = api.follow(
        serverId,
        (event) => {
          append(sessionKey, runKey, event)
          if (isTerminal(event)) stops.current.delete(runKey)
        },
        () => {
          stops.current.delete(runKey)
          // the socket closing before a final event means the app went away mid-answer
          append(sessionKey, runKey, { type: 'error', code: 'connection_lost', message: 'Lost the connection to the app before the answer finished.' })
        },
      )
      stops.current.set(runKey, stop)
    },
    [append],
  )

  /**
   * Sends a prompt: into the session `sessionKey`, or as the start of a new one, which is then
   * the one on screen. A new session takes `picks` with it; a session that exists keeps its own.
   * Resolves to the id the app knows the session by, or to nothing when the app did not take it.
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
      // the pictures are sent once and then shown from the page's own copy, so the run does not carry them twice
      const { images, ...said } = prompt
      const request: PromptRequest = { ...said, agent: agent.id, conversation: conversations.current.get(key) }
      if (!sessionKey) {
        // the session is told once what it is about; the app keeps it for the messages that follow
        if (picks.repos.length > 0) request.repos = picks.repos.map((repo) => repo.name)
        if (picks.clusters.length > 0) request.clusters = picks.clusters.map((cluster) => cluster.context)
      }
      const run: Run = {
        key: runKey,
        request,
        images: (images ?? []).map((image) => ({ name: image.name, src: image.dataUrl })),
        agent: { id: agent.id, label: agent.label },
        events: [],
        times: [],
        state: 'sending',
        testMode,
        startedAt: Date.now(),
      }
      setSessions((all) =>
        all.some((session) => session.key === key)
          ? all.map((session) => (session.key === key ? { ...session, runs: [...session.runs, run] } : session))
          : [{ key, title: titleOf(prompt.prompt), runs: [run], startedAt: Date.now(), picks }, ...all],
      )
      setCurrentKey(key)
      try {
        const accepted = await api.submit(images && images.length > 0 ? { ...request, images } : request)
        conversations.current.set(key, accepted.conversation)
        setSessions((all) => all.map((session) => (session.key === key ? { ...session, conversation: accepted.conversation } : session)))
        // the app says where it saved each picture, in the order they were sent: that is what they are called from now on
        const saved = accepted.images ?? []
        update(key, runKey, (current) => ({
          ...current,
          serverId: accepted.id,
          state: 'streaming',
          images: current.images?.map((image, index) => (saved[index] ? { ...image, name: saved[index].name || image.name, path: saved[index].path } : image)),
        }))
        follow(key, runKey, accepted.id)
        return accepted.conversation
      } catch (error) {
        append(key, runKey, {
          type: 'error',
          code: 'request_failed',
          message: error instanceof Error ? error.message : String(error),
        })
        return undefined
      }
    },
    [append, follow, update],
  )

  /**
   * Puts a session on screen, or the home page for null. One the app keeps that this page has not
   * read yet is read now; until it arrives the session shows as opening.
   */
  const open = useCallback(
    (key: string | null) => {
      const known = latest.current.sessions.find((session) => session.key === key || session.conversation === key)
      if (key === null || known) {
        setCurrentKey(known?.key ?? null)
        return
      }
      const summary = latest.current.listed.find((candidate) => candidate.id === key)
      if (!summary) return
      conversations.current.set(key, key)
      setSessions((all) => [
        { key, conversation: key, title: summary.title, runs: [], startedAt: Date.parse(summary.created), picks: picksOf(summary), opening: summary },
        ...all,
      ])
      setCurrentKey(key)
      api
        .session(key)
        .then((detail) => {
          const runs = detail.turns.map((turn) => runOf(turn, turn.id === detail.activeTurn))
          setSessions((all) =>
            all.map((session) =>
              session.key === key ? { ...session, title: detail.summary.title, picks: picksOf(detail.summary), runs, opening: undefined } : session,
            ),
          )
          // it may be answering right now, started before the page was loaded again
          if (detail.activeTurn) follow(key, detail.activeTurn, detail.activeTurn)
        })
        .catch((error: unknown) => {
          const problem = error instanceof Error ? error.message : String(error)
          setSessions((all) => all.map((session) => (session.key === key ? { ...session, opening: undefined, problem } : session)))
        })
    },
    [follow],
  )

  /** Removes a session for good: from this page and from what the app keeps. */
  const forget = useCallback(async (key: string) => {
    const session = latest.current.sessions.find((candidate) => candidate.key === key)
    const id = session ? session.conversation : key
    // the app refuses while the session is answering, and says so
    if (id) await api.forget(id)
    session?.runs.forEach((run) => stops.current.get(run.key)?.())
    conversations.current.delete(key)
    setSessions((all) => all.filter((candidate) => candidate.key !== key))
    setListed((all) => all.filter((candidate) => candidate.id !== id))
    setCurrentKey((shown) => (shown === key ? null : shown))
  }, [])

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

  // what this page has open is newer than what the list said about it
  const kept = useMemo(() => listed.filter((summary) => !sessions.some((session) => session.conversation === summary.id)), [listed, sessions])
  const current = sessions.find((session) => session.key === currentKey) ?? null
  return { sessions, kept, current, open, send, cancel, decide, answer, forget }
}
