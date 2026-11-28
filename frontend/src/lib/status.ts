import type { DotKind } from '../components/ui/StatusDot'
import type { DevinStatus } from '../types/devin'
import type { AgentInfo, BridgeStatus } from '../types/triage'

export interface Summary {
  kind: DotKind
  label: string
  pulse?: boolean
}

/** One line that says where the connection to the chosen agent in VS Code stands. */
export function bridgeSummary(status: BridgeStatus | null, agent: AgentInfo | undefined, unreachable: boolean): Summary {
  if (unreachable) return { kind: 'error', label: 'App backend not reachable' }
  if (!status?.connected || !agent) return { kind: 'muted', label: 'Waiting for VS Code', pulse: true }
  if (status.testMode) return { kind: 'warning', label: 'Test mode · fake bridge' }
  if (!agent.available) return { kind: 'warning', label: `VS Code connected · ${agent.label} not ready` }
  const count = agent.models.length
  return { kind: 'ok', label: `${agent.label} connected · ${count} model${count === 1 ? '' : 's'}` }
}

/** One line that says where the Devin connection stands. */
export function devinSummary(status: DevinStatus | null, checking: boolean, unreachable: boolean): Summary {
  if (unreachable) return { kind: 'error', label: 'App backend not reachable' }
  if (!status) return { kind: 'muted', label: 'Checking Devin', pulse: true }
  if (!status.configured) return { kind: 'warning', label: 'Devin is not set up' }
  if (status.reachable === false) return { kind: 'error', label: 'Devin not reachable' }
  if (status.reachable === undefined || status.reachable === null) return { kind: 'muted', label: 'Checking Devin', pulse: checking }
  if (status.standIn) return { kind: 'warning', label: 'Test mode · stand-in for Devin' }
  return { kind: 'ok', label: 'Devin connected' }
}

/** Whether a session can be started with Devin now. Not yet checked counts as yes: the send says so if not. */
export const devinReady = (status: DevinStatus | null): boolean => !!status?.configured && status.reachable !== false
