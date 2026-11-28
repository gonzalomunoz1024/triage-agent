import { useCallback, useEffect, useMemo, useState } from 'react'
import type { BridgeStatus, Run } from '../types/triage'
import { answerText } from './usePromptRuns'

export type CheckId = 'connected' | 'models' | 'roundTrip' | 'structured' | 'tool' | 'oc' | 'repo' | 'command'

export interface Check {
  id: CheckId
  title: string
  hint: string
  /** the stretch check does not block Phase 0 */
  optional?: boolean
  /** ISO time it first passed against real Copilot; kept across reloads */
  passedAt?: string
  /** passing right now, but only against the fake bridge */
  passingInTestMode: boolean
}

const DEFINITIONS: Array<Pick<Check, 'id' | 'title' | 'hint' | 'optional'>> = [
  { id: 'connected', title: 'Extension installed and connected', hint: 'Install the .vsix and reload VS Code.' },
  { id: 'models', title: 'Copilot models visible', hint: 'Run "Triage Bridge: Ping Copilot" in VS Code and choose Allow.' },
  { id: 'roundTrip', title: 'Prompt round trip', hint: 'Send any prompt and watch the answer stream in.' },
  { id: 'structured', title: 'Structured answer', hint: 'Send a prompt with "JSON answer" on.' },
  { id: 'tool', title: 'Tool call', hint: 'Send a prompt that needs a tool, such as one of the last two samples.', optional: true },
  { id: 'oc', title: 'Real oc command', hint: 'Send the sample "Check my project with oc".', optional: true },
  { id: 'repo', title: 'Repository workspace', hint: 'Send the sample "Look at a repository".', optional: true },
  { id: 'command', title: 'Command on this Mac', hint: 'Ask for something that needs a shell command, then approve it.', optional: true },
]

const STORAGE_KEY = 'triage-phase0-checks'

type Passed = Partial<Record<CheckId, string>>

function load(): Passed {
  try {
    return JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '{}') as Passed
  } catch {
    return {}
  }
}

function evaluate(status: BridgeStatus | null, runs: Run[], testMode: boolean): Record<CheckId, boolean> {
  const mine = runs.filter((run) => run.testMode === testMode)
  const connected = !!status?.connected && status.testMode === testMode
  return {
    connected,
    models: connected && status.models.length > 0,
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
 * The checklist. A check is recorded as passed only when it passes against the real
 * extension; passes against the fake bridge are shown but never stored.
 */
export function useChecks(status: BridgeStatus | null, runs: Run[]) {
  const [passed, setPassed] = useState<Passed>(load)

  const real = useMemo(() => evaluate(status, runs, false), [status, runs])
  const test = useMemo(() => evaluate(status, runs, true), [status, runs])

  useEffect(() => {
    setPassed((current) => {
      const newly = DEFINITIONS.filter((d) => real[d.id] && !current[d.id])
      if (newly.length === 0) return current
      const next = { ...current }
      for (const definition of newly) next[definition.id] = new Date().toISOString()
      localStorage.setItem(STORAGE_KEY, JSON.stringify(next))
      return next
    })
  }, [real])

  const reset = useCallback(() => {
    localStorage.removeItem(STORAGE_KEY)
    setPassed({})
  }, [])

  const checks: Check[] = DEFINITIONS.map((definition) => ({
    ...definition,
    passedAt: passed[definition.id],
    passingInTestMode: test[definition.id],
  }))
  return { checks, reset }
}
