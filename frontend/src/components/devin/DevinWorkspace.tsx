import { useState, type ReactNode } from 'react'
import type { DevinChecks, useDevinSetup, useDevinTriages } from '../../hooks/useDevin'
import { devinApi } from '../../lib/devinApi'
import { cx } from '../../lib/cx'
import type { ClusterStatus, WorkspaceStatus } from '../../types/triage'
import type { DevinCheck, DevinStatus, DevinTriageRequest } from '../../types/devin'
import { Button } from '../ui/Button'
import { Card } from '../ui/Card'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { formatTime, formatWhen } from './fields'
import { NewTriageForm } from './NewTriageForm'
import { STAGE } from './stage'
import { TriageView } from './TriageView'

interface Props {
  clusters: ClusterStatus | null
  workspace: WorkspaceStatus | null
  /** every triage and the open one; kept by the page so the tab title works from either agent */
  devin: ReturnType<typeof useDevinTriages>
  /** whether Devin is set up, its playbooks and the checks; kept by the page so the header can show it */
  setup: ReturnType<typeof useDevinSetup>
  /** the panels the Copilot path shows too: repositories and clusters */
  panels: ReactNode
}

/**
 * The Devin path, laid out like the Copilot path: the work in the middle (a new triage, or the open
 * one) and the same side panels on the right, with the triages and the Devin checks on top. Devin
 * runs in its own machines; this app gathers evidence and relays.
 */
export function DevinWorkspace({ clusters, workspace, devin, setup, panels }: Props) {
  const { triages, selected, select, upsert } = devin
  const [template, setTemplate] = useState<DevinTriageRequest | null>(null)
  const devinReady = !!setup.status?.configured && setup.status.reachable !== false

  return (
    <main className="mx-auto grid w-full max-w-6xl grid-cols-[minmax(0,1fr)] gap-6 px-4 py-6 sm:px-6 lg:grid-cols-[minmax(0,1fr)_340px]">
      <div className="min-w-0 space-y-6">
        {selected ? (
          <TriageView
            triage={selected}
            onChange={upsert}
            onStartAgain={(triage) => {
              setTemplate(triage.request)
              select(null)
            }}
          />
        ) : (
          <NewTriageForm
            key={template ? JSON.stringify(template) : 'blank'}
            clusters={clusters}
            workspace={workspace}
            playbooks={setup.playbooks}
            playbooksError={setup.playbooksError}
            devinReady={devinReady}
            defaultMode={setup.status?.mode}
            template={template}
            onStart={async (request) => {
              const triage = await devinApi.start(request)
              upsert(triage)
              return triage
            }}
            onStarted={(id) => select(id)}
          />
        )}
      </div>

      <aside className="min-w-0 space-y-6">
        <Card
          title="Triages"
          action={
            <Button
              size="sm"
              variant={selected ? 'primary' : 'capsule'}
              onClick={() => {
                setTemplate(null)
                select(null)
              }}
            >
              New triage
            </Button>
          }
        >
          <nav aria-label="Triages" className="-mx-2 max-h-80 space-y-1 overflow-y-auto">
            {triages.length === 0 && <p className="px-2 text-caption text-tertiary">No triages yet.</p>}
            {triages.map((triage) => {
              const stage = STAGE[triage.stage]
              return (
                <button
                  key={triage.id}
                  type="button"
                  onClick={() => select(triage.id)}
                  aria-current={selected?.id === triage.id ? 'true' : undefined}
                  className={cx(
                    'w-full rounded-md px-2 py-2 text-left transition-colors',
                    selected?.id === triage.id ? 'bg-surface-secondary' : 'hover:bg-surface-secondary',
                  )}
                >
                  <span className="flex items-center gap-2 text-caption2 text-tertiary">
                    <StatusDot kind={stage.dot} pulse={stage.pulse} />
                    {stage.label} · {formatWhen(triage.createdAt)}
                  </span>
                  <span className="mt-0.5 line-clamp-2 block text-footnote text-primary">
                    {triage.session?.title ?? (triage.request.issue || 'Screenshot only')}
                  </span>
                </button>
              )
            })}
          </nav>
        </Card>

        <DevinChecksPanel
          status={setup.status}
          checks={setup.checks}
          error={setup.checksError}
          checking={setup.checking}
          onRun={(uploads) => void (uploads ? setup.runChecks(true) : setup.check())}
        />
        {panels}
      </aside>
    </main>
  )
}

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
function DevinChecksPanel({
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
