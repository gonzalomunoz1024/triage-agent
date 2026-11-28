import type { BridgeStatus } from '../types/triage'
import { CopyIconButton } from './CopyButton'
import { Card } from './ui/Card'
import { Icon } from './ui/Icons'

import { BRIDGE_VERSION } from '../lib/version'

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

/** Shown until Copilot is usable: either VS Code is not connected, or it lists no models. */
export function ConnectCard({ status, unreachable }: { status: BridgeStatus | null; unreachable: boolean }) {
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

  if (status?.connected && status.models.length === 0) {
    return (
      <Card title="VS Code is connected, but Copilot is not available yet">
        <ol className="space-y-3">
          <Step n={1}>
            In VS Code open the Command Palette and run <strong>Triage Bridge: Ping Copilot</strong>.
          </Step>
          <Step n={2}>
            When VS Code asks whether Triage Bridge may use Copilot's language models, choose <strong>Allow</strong>.
          </Step>
          <Step n={3}>
            If it reports that no models are available, check that GitHub Copilot Chat is installed and signed in. The details panel on
            the right shows what the extension can see.
          </Step>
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
        <Step n={3}>
          Open the Command Palette, run <strong>Triage Bridge: Ping Copilot</strong> and choose <strong>Allow</strong> when VS Code asks.
        </Step>
      </ol>
      <p className="mt-4 flex items-center gap-2 text-caption text-tertiary">
        <span className="h-1.5 w-1.5 animate-pulse-subtle rounded-full bg-tertiary" />
        Waiting for the extension. This page updates as soon as it connects.
      </p>
    </Card>
  )
}
