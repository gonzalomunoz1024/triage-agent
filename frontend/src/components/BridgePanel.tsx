import { guideFor } from '../lib/agents'
import { BRIDGE_VERSION, isOlder } from '../lib/version'
import type { AgentInfo, BridgeStatus } from '../types/triage'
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

/** What the chosen agent reported about itself: its state, where it was found, and its models. */
function AgentFacts({ agent, fake }: { agent: AgentInfo; fake: boolean }) {
  const facts = guideFor(agent).facts.flatMap(({ key, label, show }) => {
    const value = agent.details[key]
    return value === undefined || value === null || value === '' ? [] : [{ label, value: show ? show(value) : String(value) }]
  })
  return (
    <>
      <h3 className="mb-1 mt-4 text-caption font-medium text-secondary">{fake ? `${agent.label} (fake)` : agent.label}</h3>
      <dl className="divide-y divide-stroke-light">
        <Fact label="State" value={agent.available ? 'Ready' : 'Not ready'} />
        {facts.map((fact) => (
          <Fact key={fact.label} label={fact.label} value={fact.value} />
        ))}
      </dl>
      {!agent.available && agent.problem && <p className="mt-2 text-caption text-tertiary">{agent.problem}</p>}

      <h3 className="mb-1 mt-4 text-caption font-medium text-secondary">
        Models {agent.label} offers ({agent.models.length})
      </h3>
      {agent.models.length === 0 ? (
        <p className="text-caption text-tertiary">None listed.</p>
      ) : (
        <ul className="space-y-1">
          {agent.models.map((model) => (
            <li key={model.id} className="flex items-baseline justify-between gap-3 text-caption">
              <span className="min-w-0 truncate text-primary">{model.name}</span>
              {model.maxInputTokens > 0 && (
                <span className="shrink-0 tabular-nums text-tertiary">{Math.round(model.maxInputTokens / 1000)}k input</span>
              )}
            </li>
          ))}
        </ul>
      )}
    </>
  )
}

/**
 * Everything the extension reported about itself and about the chosen agent, on one screen. When
 * a check fails, this panel is what tells us whether it is the install, the VS Code version, the
 * agent, or a policy.
 */
export function BridgePanel({ status, agent }: { status: BridgeStatus | null; agent: AgentInfo | undefined }) {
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
            {'claudeCodeExtension' in env && <Fact label="Claude Code extension" value={extension(env.claudeCodeExtension)} />}
            <Fact label="Language Model API" value={yesNo(env.lmApi)} />
            <Fact label="Tool calling API" value={yesNo(env.toolApi)} />
            <Fact label="Windows connected" value={String(status.windows)} />
            {vscodeTools && !fake && <Fact label="VS Code tools visible" value={String(vscodeTools.length)} />}
          </dl>

          {outdated && (
            <div className="mt-3 rounded-md bg-warning-tint p-3 text-caption text-primary">
              Triage Bridge {installed} is connected, and this app comes with {BRIDGE_VERSION}, which adds Claude as an agent next to Copilot. Update it, then reload VS Code:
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

          {agent && <AgentFacts agent={agent} fake={fake} />}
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
