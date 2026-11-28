import { BRIDGE_VERSION, isOlder } from '../lib/version'
import type { BridgeStatus } from '../types/triage'
import { CopyIconButton } from './CopyButton'
import { Card } from './ui/Card'

function yesNo(value: unknown): string {
  return value === true ? 'Yes' : value === false ? 'No' : 'Unknown'
}

function extension(value: unknown): string {
  if (!value || typeof value !== 'object') return 'Not installed'
  const { version, active } = value as { version?: string; active?: boolean }
  return `${version ?? '?'}${active ? '' : ' (not active yet)'}`
}

function Fact({ label, value }: { label: string; value: string }) {
  return (
    <div className="flex items-baseline justify-between gap-4 py-1">
      <dt className="shrink-0 text-caption text-tertiary">{label}</dt>
      <dd className="min-w-0 break-words text-right text-caption text-primary">{value}</dd>
    </div>
  )
}

/**
 * Everything the extension reported about itself, on one screen. When a check fails, this panel
 * is what tells us whether it is the install, the VS Code version, Copilot, or a policy.
 */
export function BridgePanel({ status }: { status: BridgeStatus | null }) {
  const env = status?.environment ?? {}
  const fake = env.fake === true
  const installed = typeof env.extensionVersion === 'string' ? env.extensionVersion : ''
  const outdated = !fake && isOlder(installed, BRIDGE_VERSION)
  const update = `code --install-extension prebuilt/triage-bridge-${BRIDGE_VERSION}.vsix`
  const vscodeTools = Array.isArray(env.vscodeTools) ? env.vscodeTools.map(String) : null
  return (
    <Card title="Bridge details">
      {!status?.connected ? (
        <p className="text-caption text-tertiary">Nothing to show until the extension connects.</p>
      ) : (
        <>
          <dl className="divide-y divide-stroke-light">
            <Fact label="Editor" value={fake ? 'None (fake bridge)' : `${String(env.appName ?? 'VS Code')} ${String(env.vscodeVersion ?? '')}`} />
            <Fact label="Triage Bridge" value={fake ? 'Fake bridge for testing' : String(env.extensionVersion ?? 'unknown')} />
            <Fact label="Copilot Chat extension" value={fake ? 'Not checked' : extension(env.copilotChatExtension)} />
            <Fact label="Language Model API" value={yesNo(env.lmApi)} />
            <Fact label="Tool calling API" value={yesNo(env.toolApi)} />
            <Fact label="Windows connected" value={String(status.windows)} />
            {vscodeTools && !fake && <Fact label="VS Code tools visible" value={String(vscodeTools.length)} />}
          </dl>

          {outdated && (
            <div className="mt-3 rounded-md bg-warning-tint p-3 text-caption text-primary">
              Triage Bridge {installed} is connected. Version {BRIDGE_VERSION} adds shell commands, VS Code's own tools and a safer pairing with this app. Update it, then reload VS Code:
              <span className="mt-1.5 flex items-center gap-1 rounded-sm bg-surface py-0.5 pl-2 pr-0.5">
                <code className="min-w-0 flex-1 overflow-x-auto whitespace-nowrap font-mono text-caption2">{update}</code>
                <CopyIconButton text={update} label="Copy command" />
              </span>
            </div>
          )}

          {vscodeTools && vscodeTools.length > 0 && !fake && (
            <details className="mt-3 text-caption">
              <summary className="cursor-pointer text-secondary">VS Code's own tools ({vscodeTools.length})</summary>
              <p className="mt-1.5 break-words font-mono text-caption2 text-tertiary">{vscodeTools.join(', ')}</p>
            </details>
          )}

          <h3 className="mb-1 mt-4 text-caption font-medium text-secondary">{fake ? 'Models from the fake bridge' : 'Models Copilot offers to extensions'} ({status.models.length})</h3>
          {status.models.length === 0 ? (
            <p className="text-caption text-tertiary">None listed.</p>
          ) : (
            <ul className="space-y-1">
              {status.models.map((model) => (
                <li key={model.id} className="flex items-baseline justify-between gap-3 text-caption">
                  <span className="min-w-0 truncate text-primary">{model.name}</span>
                  <span className="shrink-0 tabular-nums text-tertiary">{Math.round(model.maxInputTokens / 1000)}k input</span>
                </li>
              ))}
            </ul>
          )}
        </>
      )}
      {status && (
        <p className="mt-4 break-all border-t border-stroke-light pt-3 text-caption2 text-tertiary">
          Pairing token file: <span className="font-mono">{status.pairingTokenFile}</span>
        </p>
      )}
    </Card>
  )
}
