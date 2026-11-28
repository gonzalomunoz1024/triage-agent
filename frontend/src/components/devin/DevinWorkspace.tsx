import { useState } from 'react'
import { useDevinSetup, useDevinTriages } from '../../hooks/useDevin'
import { devinApi } from '../../lib/devinApi'
import { cx } from '../../lib/cx'
import type { ClusterStatus } from '../../types/triage'
import type { DevinStatus, DevinTriageRequest } from '../../types/devin'
import { Button } from '../ui/Button'
import { Card } from '../ui/Card'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { formatWhen } from './fields'
import { NewTriageForm } from './NewTriageForm'
import { STAGE } from './stage'
import { TriageView } from './TriageView'

/**
 * The Devin path: a list of triages on the left, and either a new triage or the selected one in
 * the middle. Devin runs in its own machines; this app gathers evidence and relays.
 */
export function DevinWorkspace({ backendReachable, clusters }: { backendReachable: boolean; clusters: ClusterStatus | null }) {
  const setup = useDevinSetup(backendReachable)
  const { triages, selected, select, upsert } = useDevinTriages(backendReachable)
  const [template, setTemplate] = useState<DevinTriageRequest | null>(null)
  const devinReady = !!setup.status?.configured && setup.status.reachable !== false

  return (
    <div className="grid gap-6 lg:grid-cols-[260px_minmax(0,1fr)]">
      <aside className="space-y-4">
        <Button
          variant={selected ? 'secondary' : 'primary'}
          className="w-full"
          onClick={() => {
            setTemplate(null)
            select(null)
          }}
        >
          New triage
        </Button>
        <nav aria-label="Triages" className="space-y-1">
          {triages.length === 0 && <p className="px-2 text-caption text-tertiary">No triages yet.</p>}
          {triages.map((triage) => {
            const stage = STAGE[triage.stage]
            return (
              <button
                key={triage.id}
                type="button"
                onClick={() => select(triage.id)}
                className={cx(
                  'w-full rounded-md px-3 py-2 text-left transition-colors',
                  selected?.id === triage.id ? 'bg-surface shadow-card' : 'hover:bg-surface',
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
        <SetupCard status={setup.status} checking={setup.checking} onCheck={() => void setup.check()} />
      </aside>

      <div className="min-w-0">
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
            playbooks={setup.playbooks}
            playbooksError={setup.playbooksError}
            devinReady={devinReady}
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
    </div>
  )
}

function SetupCard({ status, checking, onCheck }: { status: DevinStatus | null; checking: boolean; onCheck: () => void }) {
  const kind = !status ? 'muted' : !status.configured ? 'warning' : status.reachable === false ? 'error' : status.reachable ? 'ok' : 'muted'
  const label = !status
    ? 'Checking Devin…'
    : !status.configured
      ? 'Devin is not set up'
      : status.reachable === false
        ? 'Devin refused or could not be reached'
        : status.reachable
          ? 'Connected to Devin'
          : 'Devin settings found'
  return (
    <Card title="Devin">
      <div className="space-y-2 text-caption">
        <p className="flex items-center gap-2 text-primary">
          <StatusDot kind={kind} pulse={checking} />
          {label}
        </p>
        {status?.apiHost && (
          <p className="break-all text-tertiary">
            {status.apiHost} · {status.orgId} · {status.auth === 'oauth' ? 'OAuth client' : 'token'}
          </p>
        )}
        {status?.problem && (
          <p className="flex items-start gap-1.5 text-secondary">
            <Icon name="info" size={13} className="mt-0.5 shrink-0" />
            <span>
              {status.problem}
              {!status.configured && ' Put the settings in ~/.triage-agent/devin.properties, then restart the app.'}
            </span>
          </p>
        )}
        <Button size="sm" variant="capsule" disabled={checking} onClick={onCheck}>
          Check again
        </Button>
      </div>
    </Card>
  )
}
