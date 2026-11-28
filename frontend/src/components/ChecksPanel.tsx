import type { Check } from '../hooks/useChecks'
import { cx } from '../lib/cx'
import { Card } from './ui/Card'
import { Icon } from './ui/Icons'

function time(iso: string): string {
  return new Date(iso).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })
}

function Row({ check, testMode, agentLabel }: { check: Check; testMode: boolean; agentLabel: string }) {
  const passed = !!check.passedAt
  const testOnly = !passed && testMode && check.passingInTestMode
  return (
    <li className="flex gap-3">
      <span
        className={cx(
          'mt-0.5 flex h-5 w-5 shrink-0 items-center justify-center rounded-full',
          passed ? 'bg-healthy text-white' : testOnly ? 'bg-warning-tint text-warning' : 'border border-stroke text-transparent',
        )}
      >
        <Icon name="check" size={12} strokeWidth={2.6} />
      </span>
      <div className="min-w-0">
        <div className="text-sm text-primary">
          {check.title}
          {check.optional && <span className="ml-1.5 text-caption text-tertiary">optional</span>}
        </div>
        <div className="text-caption text-tertiary">
          {passed ? `Passed at ${time(check.passedAt!)}` : testOnly ? `Works with the fake bridge. Not yet proven with ${agentLabel}.` : check.hint}
        </div>
      </div>
    </li>
  )
}

interface Props {
  checks: Check[]
  /** the agent these checks are about */
  agentLabel: string
  testMode: boolean
  onReset: () => void
}

/** The four checks every agent has to pass, plus the optional ones that prove tool calls and real commands. */
export function ChecksPanel({ checks, agentLabel, testMode, onReset }: Props) {
  const required = checks.filter((check) => !check.optional)
  const passed = required.filter((check) => check.passedAt).length
  const anyPassed = checks.some((check) => check.passedAt)
  return (
    <Card
      title={`Checks · ${agentLabel}`}
      action={
        anyPassed && (
          <button onClick={onReset} className="text-caption text-tertiary underline-offset-2 hover:text-primary hover:underline">
            Reset
          </button>
        )
      }
    >
      <p className={cx('mb-4 text-sm font-medium', passed === required.length ? 'text-healthy' : 'text-primary')}>
        {passed === required.length ? `${agentLabel} works through the bridge` : `${passed} of ${required.length} required checks passed`}
      </p>
      <ul className="space-y-3.5">
        {checks.map((check) => (
          <Row key={check.id} check={check} testMode={testMode} agentLabel={agentLabel} />
        ))}
      </ul>
      {testMode && (
        <p className="mt-4 flex items-start gap-2 rounded-md bg-warning-tint p-3 text-caption text-primary">
          <Icon name="info" size={14} className="mt-px shrink-0 text-warning" />
          The fake bridge is connected, so answers are canned. Checks are only recorded with the real extension.
        </p>
      )}
    </Card>
  )
}
