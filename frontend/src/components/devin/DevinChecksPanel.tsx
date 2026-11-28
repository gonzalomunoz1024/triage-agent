import type { DevinChecks } from '../../hooks/useDevin'
import { cx } from '../../lib/cx'
import type { DevinCheck, DevinStatus } from '../../types/devin'
import { Card } from '../ui/Card'
import { Icon } from '../ui/Icons'
import { formatTime } from './fields'

const CHECK_HINT: Record<DevinCheck['id'], string> = {
  settings: 'Where Devin is and how the app signs in',
  connect: 'An authenticated call to Devin',
  uploads: 'Sending files to Devin',
  playbooks: 'Listing and saving playbooks',
  oc: 'Your oc logins, for the evidence',
  git: 'git, for repositories Devin cannot see',
}

function CheckRow({ check }: { check: DevinCheck }) {
  return (
    <li className="flex gap-3">
      <span
        className={cx(
          'mt-0.5 flex h-5 w-5 shrink-0 items-center justify-center rounded-full',
          check.state === 'ok'
            ? 'bg-healthy text-white'
            : check.state === 'untested'
              ? 'border border-stroke text-transparent'
              : check.state === 'warning'
                ? 'bg-warning-tint text-warning'
                : 'bg-critical-tint text-critical',
        )}
      >
        <Icon name={check.state === 'ok' || check.state === 'untested' ? 'check' : 'warning'} size={12} strokeWidth={2.6} />
      </span>
      <div className="min-w-0">
        <div className="text-sm text-primary">{check.title}</div>
        <div className="break-words text-caption text-tertiary">{check.detail || CHECK_HINT[check.id]}</div>
      </div>
    </li>
  )
}

/** The Devin counterpart of the Copilot checks: everything the flow depends on, tried from this Mac. */
export function DevinChecksPanel({
  status,
  checks,
  error,
  checking,
  onRun,
}: {
  status: DevinStatus | null
  checks: DevinChecks | null
  error: string | null
  checking: boolean
  onRun: (uploads: boolean) => void
}) {
  const items = checks?.items ?? []
  const failed = items.filter((item) => item.state === 'failed').length
  const warnings = items.filter((item) => item.state === 'warning').length
  const headline = !status
    ? 'Checking Devin…'
    : !status.configured
      ? 'Devin is not set up'
      : items.length === 0
        ? checking
          ? 'Checking Devin…'
          : 'Not checked yet'
        : failed > 0
          ? `${failed} of ${items.length} checks failed`
          : warnings > 0
            ? 'Devin works, with limits'
            : 'Devin is ready'
  const uploadsUntested = items.some((item) => item.id === 'uploads' && item.state === 'untested')
  return (
    <Card
      title="Devin checks"
      action={
        <button
          onClick={() => onRun(false)}
          disabled={checking}
          className="text-caption text-tertiary underline-offset-2 hover:text-primary hover:underline disabled:opacity-50"
        >
          {checking ? 'Checking…' : 'Run checks'}
        </button>
      }
    >
      <p
        className={cx(
          'mb-1 text-sm font-medium',
          items.length > 0 && failed === 0 && warnings === 0 && status?.configured ? 'text-healthy' : 'text-primary',
        )}
      >
        {headline}
      </p>
      {status?.apiHost && (
        <p className="mb-4 break-all text-caption2 text-tertiary">
          {status.apiHost} · {status.orgId} · {status.auth === 'oauth' ? 'OAuth client' : 'token'}
          {checks ? ` · checked at ${formatTime(checks.at)}` : ''}
        </p>
      )}
      {status && !status.configured && (
        <p className="mb-4 flex items-start gap-1.5 text-caption text-secondary">
          <Icon name="info" size={13} className="mt-0.5 shrink-0" />
          <span>{status.problem} Put the settings in ~/.triage-agent/devin.properties, then restart the app.</span>
        </p>
      )}
      {items.length > 0 && (
        <ul className="space-y-3.5">
          {items.map((item) => (
            <CheckRow key={item.id} check={item} />
          ))}
        </ul>
      )}
      {error && (
        <p role="alert" className="mt-3 break-words rounded-md bg-critical-tint p-3 text-caption text-primary">
          {error}
        </p>
      )}
      {status?.configured && uploadsUntested && failed === 0 && (
        <p className="mt-4 text-caption text-tertiary">
          <button
            onClick={() => onRun(true)}
            disabled={checking}
            className="text-accent underline-offset-2 hover:underline disabled:opacity-50"
          >
            Send a small test file
          </button>{' '}
          to Devin to check uploads. It is a few bytes of text.
        </p>
      )}
      {status?.standIn && (
        <p className="mt-4 flex items-start gap-2 rounded-md bg-warning-tint p-3 text-caption text-primary">
          <Icon name="info" size={14} className="mt-px shrink-0 text-warning" />
          The app is pointed at a stand-in on this Mac, not at Devin, so answers are canned. This proves the app, not your Devin.
        </p>
      )}
    </Card>
  )
}
