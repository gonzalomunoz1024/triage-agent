import { useCallback, useEffect, useMemo, useState } from 'react'
import { guideFor } from '../lib/agents'
import type { AgentInfo, BridgeStatus, Run } from '../types/triage'
import { answerText } from '../lib/runs'

export type CheckId = 'connected' | 'models' | 'roundTrip' | 'structured' | 'tool' | 'oc' | 'repo' | 'command'

export interface Check {
  id: CheckId
  title: string
  hint: string
  /** the stretch check does not block Phase 0 */
  optional?: boolean
  /** ISO time it first passed against the real agent; kept across reloads */
  passedAt?: string
  /** passing right now, but only against the fake bridge */
  passingInTestMode: boolean
}

type Definition = Pick<Check, 'id' | 'title' | 'hint' | 'optional'>

/** The same checks for every agent; only the one about the agent itself is worded for it. */
const definitions = (agent: AgentInfo | undefined): Definition[] => [
  { id: 'connected', title: 'Extension installed and connected', hint: 'Install the .vsix and reload VS Code.' },
  { id: 'models', title: `${agent?.label ?? 'Agent'} ready`, hint: `Run "${guideFor(agent).ping}" in VS Code.` },
  { id: 'roundTrip', title: 'Prompt round trip', hint: 'Send any prompt and watch the answer stream in.' },
  { id: 'structured', title: 'Structured answer', hint: 'Send the sample "Structured diagnosis", or turn on "JSON answer" under Options.' },
  { id: 'tool', title: 'Tool call', hint: 'Send a prompt that needs a tool, such as one of the last two samples.', optional: true },
  { id: 'oc', title: 'Real oc command', hint: 'Send the sample "Check my project with oc".', optional: true },
  { id: 'repo', title: 'Repository workspace', hint: 'Send the sample "Look at a repository".', optional: true },
  { id: 'command', title: 'Command on this Mac', hint: 'Ask for something that needs a shell command, then approve it.', optional: true },
]

const CHECK_IDS: CheckId[] = ['connected', 'models', 'roundTrip', 'structured', 'tool', 'oc', 'repo', 'command']

/** Each agent keeps its own record. Copilot's key is the one from before there was a second agent. */
const storageKey = (agentId: string) => (agentId === 'copilot' ? 'triage-phase0-checks' : `triage-checks-${agentId}`)

type Passed = Partial<Record<CheckId, string>>

function load(agentId: string): Passed {
  try {
    return JSON.parse(localStorage.getItem(storageKey(agentId)) ?? '{}') as Passed
  } catch {
    return {}
  }
}

function evaluate(status: BridgeStatus | null, agent: AgentInfo | undefined, runs: Run[], testMode: boolean): Record<CheckId, boolean> {
  const mine = runs.filter((run) => run.testMode === testMode && run.agent.id === agent?.id)
  const connected = !!status?.connected && status.testMode === testMode
  return {
    connected,
    models: connected && !!agent?.available,
    roundTrip: mine.some((run) => run.state === 'done' && answerText(run).trim().length > 0),
    structured: mine.some((run) => run.events.some((event) => event.type === 'parsed')),
    tool: mine.some((run) => run.state === 'done' && run.events.some((event) => event.type === 'tool_result')),
    // a command that really ran on a cluster: not blocked, not failed
    oc: mine.some(
      (run) =>
        run.state === 'done' &&
        run.events.some((event) => event.type === 'tool_result' && event.name === 'run_oc' && (event.outcome ?? 'ok') === 'ok'),
    ),
    // the model listed the workspace, or got a repository cloned or reused
    repo: mine.some(
      (run) =>
        run.state === 'done' &&
        run.events.some(
          (event) => event.type === 'tool_result' && (event.name === 'list_repos' || event.name === 'use_repo') && (event.outcome ?? 'ok') === 'ok',
        ),
    ),
    // a shell command the model asked for ran in VS Code and came back
    command: mine.some(
      (run) =>
        run.state === 'done' &&
        run.events.some((event) => event.type === 'tool_result' && event.name === 'triage_run_command' && (event.outcome ?? 'ok') === 'ok'),
    ),
  }
}

/**
 * The checklist for the chosen agent. A check is recorded as passed only when it passes against
 * the real extension; passes against the fake bridge are shown but never stored.
 */
export function useChecks(status: BridgeStatus | null, agent: AgentInfo | undefined, runs: Run[]) {
  const agentId = agent?.id ?? ''
  const [stored, setStored] = useState<{ agentId: string; passed: Passed }>(() => ({ agentId, passed: load(agentId) }))
  // another agent was chosen: its own record is read before anything is added to it
  const passed = stored.agentId === agentId ? stored.passed : load(agentId)
  if (stored.agentId !== agentId) setStored({ agentId, passed })

  const real = useMemo(() => evaluate(status, agent, runs, false), [status, agent, runs])
  const test = useMemo(() => evaluate(status, agent, runs, true), [status, agent, runs])

  useEffect(() => {
    if (!agentId) return
    setStored((current) => {
      if (current.agentId !== agentId) return current
      const newly = CHECK_IDS.filter((id) => real[id] && !current.passed[id])
      if (newly.length === 0) return current
      const next = { ...current.passed }
      for (const id of newly) next[id] = new Date().toISOString()
      localStorage.setItem(storageKey(agentId), JSON.stringify(next))
      return { agentId, passed: next }
    })
  }, [real, agentId])

  const reset = useCallback(() => {
    localStorage.removeItem(storageKey(agentId))
    setStored({ agentId, passed: {} })
  }, [agentId])

  const checks: Check[] = definitions(agent).map((definition) => ({
    ...definition,
    passedAt: passed[definition.id],
    passingInTestMode: test[definition.id],
  }))
  return { checks, reset }
}
