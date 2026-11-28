import type { ThemeMode } from '../hooks/useTheme'
import type { DevinStatus } from '../types/devin'
import type { AgentInfo, BridgeStatus } from '../types/triage'
import { ThemeToggle } from './ThemeToggle'
import { StatusDot, type DotKind } from './ui/StatusDot'

interface Props {
  status: BridgeStatus | null
  /** the agent in VS Code the person chose */
  agent: AgentInfo | undefined
  unreachable: boolean
  themeMode: ThemeMode
  onCycleTheme: () => void
  /** set while the Devin path is on screen: the header then says where the Devin connection stands */
  devin?: { status: DevinStatus | null; checking: boolean }
}

/** One line that says where the connection to the chosen agent in VS Code stands. */
export function bridgeSummary(
  status: BridgeStatus | null,
  agent: AgentInfo | undefined,
  unreachable: boolean,
): { kind: DotKind; label: string; pulse?: boolean } {
  if (unreachable) return { kind: 'error', label: 'App backend not reachable' }
  if (!status?.connected || !agent) return { kind: 'muted', label: 'Waiting for VS Code', pulse: true }
  if (status.testMode) return { kind: 'warning', label: 'Test mode · fake bridge' }
  if (!agent.available) return { kind: 'warning', label: `VS Code connected · ${agent.label} not ready` }
  const count = agent.models.length
  return { kind: 'ok', label: `${agent.label} connected · ${count} model${count === 1 ? '' : 's'}` }
}

/** One line that says where the Devin connection stands. */
export function devinSummary(status: DevinStatus | null, checking: boolean, unreachable: boolean): { kind: DotKind; label: string; pulse?: boolean } {
  if (unreachable) return { kind: 'error', label: 'App backend not reachable' }
  if (!status) return { kind: 'muted', label: 'Checking Devin', pulse: true }
  if (!status.configured) return { kind: 'warning', label: 'Devin is not set up' }
  if (status.reachable === false) return { kind: 'error', label: 'Devin not reachable' }
  if (status.reachable === undefined || status.reachable === null) return { kind: 'muted', label: 'Checking Devin', pulse: checking }
  if (status.standIn) return { kind: 'warning', label: 'Test mode · stand-in for Devin' }
  return { kind: 'ok', label: 'Devin connected' }
}

export function AppHeader({ status, agent, unreachable, themeMode, onCycleTheme, devin }: Props) {
  const summary = devin ? devinSummary(devin.status, devin.checking, unreachable) : bridgeSummary(status, agent, unreachable)
  return (
    <header className="glass sticky top-0 z-40 border-b border-stroke-light">
      <div className="mx-auto flex h-14 w-full max-w-6xl items-center gap-4 px-4 sm:px-6">
        <div className="flex items-center gap-2 text-primary">
          <svg viewBox="0 0 100 100" width="20" height="20" className="text-accent" aria-hidden="true">
            <path d="M50 12 90 82H10z" fill="none" stroke="currentColor" strokeWidth="7" strokeLinejoin="round" opacity="0.45" />
            <circle cx="50" cy="58" r="10" fill="currentColor" />
          </svg>
          <span className="text-subheadline font-semibold tracking-tight">Triage Agent</span>
        </div>
        <span className="text-tertiary">/</span>
        <span className="text-sm text-secondary">{devin ? 'Devin' : agent ? `${agent.label} bridge` : 'Agent bridge'}</span>

        <div className="ml-auto flex items-center gap-2">
          <span
            role="status"
            className="flex items-center gap-2 rounded-full border border-stroke-light px-3 py-1.5 text-caption text-secondary"
          >
            <StatusDot kind={summary.kind} pulse={summary.pulse} />
            {summary.label}
          </span>
          <ThemeToggle mode={themeMode} onCycle={onCycleTheme} />
        </div>
      </div>
    </header>
  )
}
