import { useEffect, useState } from 'react'
import { cx } from '../lib/cx'
import { StatusDot } from './ui/StatusDot'

/** The id of an agent: one the backend lists (copilot, claude), or one with a page of its own (devin). */
export type Agent = string

const KEY = 'triage.agent'
const FALLBACK: Agent = 'copilot'

/** The chosen agent, remembered in this browser. */
export function useAgent(): [Agent, (agent: Agent) => void] {
  const [agent, setAgent] = useState<Agent>(() => {
    try {
      return localStorage.getItem(KEY) || FALLBACK
    } catch {
      return FALLBACK
    }
  })
  useEffect(() => {
    try {
      localStorage.setItem(KEY, agent)
    } catch {
      /* private window */
    }
  }, [agent])
  return [agent, setAgent]
}

export interface AgentOption {
  id: Agent
  label: string
  /** where it runs, in a few words */
  hint: string
  /** a prompt can be sent to it now; left out for an agent that does not say */
  available?: boolean
}

interface Props {
  agent: Agent
  /** one pill each; the list comes from the caller, so a new agent is one more entry there */
  options: AgentOption[]
  onChange: (agent: Agent) => void
  /** how many things wait on the person under each agent; shown on the tabs that are not open */
  badges?: Partial<Record<Agent, number>>
}

export function AgentSwitch({ agent, options, onChange, badges }: Props) {
  return (
    <div role="tablist" aria-label="Agent" className="inline-flex rounded-full border border-stroke-light bg-surface p-1 shadow-card">
      {options.map((option) => {
        const open = agent === option.id
        const waiting = open ? 0 : (badges?.[option.id] ?? 0)
        return (
          <button
            key={option.id}
            role="tab"
            type="button"
            aria-selected={open}
            title={option.available === false ? `${option.hint} · not ready yet` : option.hint}
            onClick={() => onChange(option.id)}
            className={cx(
              'flex items-center gap-2 rounded-full px-4 py-1.5 text-footnote font-medium transition-colors',
              open ? 'bg-accent text-white' : 'text-secondary hover:text-primary',
            )}
          >
            {option.available !== undefined && !open && <StatusDot kind={option.available ? 'ok' : 'muted'} className="h-1.5 w-1.5" />}
            {option.label}
            {waiting > 0 && (
              <span
                className="inline-flex min-w-4 items-center justify-center rounded-full bg-warning px-1 text-caption2 font-semibold text-white"
                aria-label={`${waiting} waiting for you`}
              >
                {waiting}
              </span>
            )}
          </button>
        )
      })}
    </div>
  )
}
