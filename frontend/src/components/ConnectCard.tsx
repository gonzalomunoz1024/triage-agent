import { guideFor } from '../lib/agents'
import { BRIDGE_VERSION } from '../lib/version'
import type { AgentInfo, BridgeStatus } from '../types/triage'
import { CopyIconButton } from './CopyButton'
import { Button } from './ui/Button'
import { Card } from './ui/Card'
import { Icon } from './ui/Icons'

const INSTALL = `code --install-extension prebuilt/triage-bridge-${BRIDGE_VERSION}.vsix`

function Step({ n, children }: { n: number; children: React.ReactNode }) {
  return (
    <li className="flex gap-3">
      <span className="mt-0.5 flex h-5 w-5 shrink-0 items-center justify-center rounded-full bg-accent-tint text-caption2 font-semibold text-accent">
        {n}
      </span>
      <div className="min-w-0 text-sm text-primary">{children}</div>
    </li>
  )
}

interface Props {
  status: BridgeStatus | null
  /** the agent the person chose; absent until the backend has answered once */
  agent: AgentInfo | undefined
  unreachable: boolean
  /** asks the agents for their state again */
  onCheckAgain: () => void
}

/** Shown until the chosen agent is usable: either VS Code is not connected, or the agent is not ready. */
export function ConnectCard({ status, agent, unreachable, onCheckAgain }: Props) {
  const guide = guideFor(agent)
  if (unreachable) {
    return (
      <Card className="border-critical/40">
        <p className="flex items-start gap-2 text-sm text-primary">
          <Icon name="warning" size={16} className="mt-0.5 shrink-0 text-critical" />
          <span>
            The page cannot reach the Triage Agent backend. Start it with <code className="font-mono text-footnote">./scripts/run.sh</code> and this
            page reconnects by itself.
          </span>
        </p>
      </Card>
    )
  }

  if (status?.connected && agent) {
    return (
      <Card
        title={`VS Code is connected, but ${agent.label} is not available yet`}
        action={
          <Button size="sm" variant="capsule" onClick={onCheckAgain}>
            Check again
          </Button>
        }
      >
        {agent.problem && (
          <p className="mb-4 flex items-start gap-2 rounded-md bg-warning-tint p-3 text-sm text-primary">
            <Icon name="warning" size={15} className="mt-0.5 shrink-0 text-warning" />
            <span>{agent.problem}</span>
          </p>
        )}
        <ol className="space-y-3">
          {guide.setup.map((step, index) => (
            <Step key={index} n={index + 1}>
              {step}
            </Step>
          ))}
        </ol>
      </Card>
    )
  }

  return (
    <Card title="Connect VS Code">
      <ol className="space-y-3">
        <Step n={1}>
          Install the extension from the repository folder:
          <span className="mt-1.5 flex items-center gap-1 rounded-md bg-surface-secondary py-1 pl-3 pr-1">
            <code className="min-w-0 flex-1 overflow-x-auto whitespace-nowrap font-mono text-footnote">{INSTALL}</code>
            <CopyIconButton text={INSTALL} label="Copy command" />
          </span>
          <span className="mt-1.5 block text-caption text-tertiary">
            No <code className="font-mono">code</code> command? In VS Code open Extensions, choose the <strong>…</strong> menu, then{' '}
            <strong>Install from VSIX…</strong> and pick that file.
          </span>
        </Step>
        <Step n={2}>
          Reload VS Code. <strong>Triage Bridge</strong> appears in the status bar at the bottom right and connects to this app by itself.
        </Step>
        <Step n={3}>{guide.firstUse}</Step>
      </ol>
      <p className="mt-4 flex items-center gap-2 text-caption text-tertiary">
        <span className="h-1.5 w-1.5 animate-pulse-subtle rounded-full bg-tertiary" />
        Waiting for the extension. This page updates as soon as it connects.
      </p>
    </Card>
  )
}
