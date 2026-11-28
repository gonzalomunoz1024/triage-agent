import { useEffect, useState } from 'react'

/** The id of an agent: one the backend lists (copilot, claude), or one with a page of its own. */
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
  /** how many things wait on the person under this agent: approvals, questions, a triage that needs them */
  waiting?: number
}
