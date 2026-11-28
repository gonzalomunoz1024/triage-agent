import { useEffect, useState } from 'react'
import { cx } from '../lib/cx'

export type Agent = 'copilot' | 'devin'

const KEY = 'triage.agent'

/** The chosen agent, remembered in this browser. */
export function useAgent(): [Agent, (agent: Agent) => void] {
  const [agent, setAgent] = useState<Agent>(() => {
    try {
      return localStorage.getItem(KEY) === 'devin' ? 'devin' : 'copilot'
    } catch {
      return 'copilot'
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

const OPTIONS: { id: Agent; label: string; hint: string }[] = [
  { id: 'copilot', label: 'Copilot', hint: 'in VS Code, runs oc here' },
  { id: 'devin', label: 'Devin', hint: 'in its own machines, through its API' },
]

interface Props {
  agent: Agent
  onChange: (agent: Agent) => void
  /** how many things wait on the person under each agent; shown on the tab that is not open */
  badges?: Partial<Record<Agent, number>>
}

export function AgentSwitch({ agent, onChange, badges }: Props) {
  return (
    <div role="tablist" aria-label="Agent" className="inline-flex rounded-full border border-stroke-light bg-surface p-1 shadow-card">
      {OPTIONS.map((option) => (
        <button
          key={option.id}
          role="tab"
          type="button"
          aria-selected={agent === option.id}
          title={option.hint}
          onClick={() => onChange(option.id)}
          className={cx(
            'rounded-full px-4 py-1.5 text-footnote font-medium transition-colors',
            agent === option.id ? 'bg-accent text-white' : 'text-secondary hover:text-primary',
          )}
        >
          {option.label}
          {agent !== option.id && (badges?.[option.id] ?? 0) > 0 && (
            <span
              className="ml-1.5 inline-flex min-w-4 items-center justify-center rounded-full bg-warning px-1 text-caption2 font-semibold text-white"
              aria-label={`${badges?.[option.id]} waiting for you`}
            >
              {badges?.[option.id]}
            </span>
          )}
        </button>
      ))}
    </div>
  )
}
