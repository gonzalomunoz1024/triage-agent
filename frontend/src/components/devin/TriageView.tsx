import { useEffect, useRef, useState } from 'react'
import { devinApi } from '../../lib/devinApi'
import { cx } from '../../lib/cx'
import type { DevinTriage, EvidenceItem, EvidenceRequest, TimelineEntry, TriageOutput } from '../../types/devin'
import { Markdown } from '../Markdown'
import { Button } from '../ui/Button'
import { Card } from '../ui/Card'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { Check, formatBytes, formatTime, INPUT } from './fields'
import { STAGE } from './stage'

interface Props {
  triage: DevinTriage
  onChange: (triage: DevinTriage) => void
  onStartAgain: (triage: DevinTriage) => void
}

const ACTIVE = new Set(['GATHERING', 'UPLOADING', 'STARTING', 'RUNNING', 'NEEDS_YOU'])

export function TriageView({ triage, onChange, onStartAgain }: Props) {
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const stage = STAGE[triage.stage]
  const session = triage.session
  const output = session?.structuredOutput
  const requests = triage.requests ?? []
  const pending = requests.filter((request) => request.status === 'PENDING')
  // the evidence is still on this Mac, so a send that failed can be tried again without gathering again
  const sendAgain = triage.stage === 'FAILED' && !session && triage.evidence.length > 0
  const hasCluster = !!triage.request.cluster?.namespace

  const act = async (name: string, action: () => Promise<DevinTriage>) => {
    setBusy(name)
    setError(null)
    try {
      onChange(await action())
      return true
    } catch (e) {
      setError((e as Error).message)
      return false
    } finally {
      setBusy(null)
    }
  }

  const send = async () => {
    const text = message.trim()
    if (!text) return
    if (await act('message', () => devinApi.message(triage.id, text))) setMessage('')
  }

  return (
    <div className="space-y-6">
      <Card>
        <div className="flex flex-wrap items-start gap-3">
          <div className="min-w-0 flex-1">
            <div className="flex items-center gap-2 text-caption text-secondary">
              <StatusDot kind={stage.dot} pulse={stage.pulse} />
              <span className="font-medium">{stage.label}</span>
              {session && session.acusConsumed > 0 && <span className="text-tertiary">· {session.acusConsumed.toFixed(1)} ACUs</span>}
            </div>
            <h2 className="mt-1 text-title3 font-semibold text-primary">{session?.title ?? firstLine(triage.request.issue)}</h2>
            <p className="mt-1 text-footnote text-secondary">{triage.error ?? triage.liveStatus ?? triage.stageNote}</p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            {session?.url && (
              <a
                href={session.url}
                target="_blank"
                rel="noreferrer"
                className="inline-flex items-center gap-1.5 rounded-md bg-surface-secondary px-3 py-1.5 text-caption font-medium text-primary hover:bg-stroke-light"
              >
                Open in Devin
                <Icon name="arrow-right" size={12} />
              </a>
            )}
            {triage.stage === 'REVIEW' && (
              <Button variant="primary" size="sm" disabled={!!busy} onClick={() => void act('launch', () => devinApi.launch(triage.id))}>
                Send to Devin
              </Button>
            )}
            {sendAgain && (
              <Button variant="primary" size="sm" disabled={!!busy} onClick={() => void act('launch', () => devinApi.launch(triage.id))}>
                Send again
              </Button>
            )}
            {session && triage.stage !== 'CANCELLED' && (
              <Button size="sm" disabled={!!busy} onClick={() => void act('refresh', () => devinApi.refresh(triage.id))}>
                {busy === 'refresh' ? 'Checking…' : 'Check again'}
              </Button>
            )}
            {(ACTIVE.has(triage.stage) || triage.stage === 'REVIEW') && (
              <Button size="sm" variant="ghost" disabled={!!busy} onClick={() => void act('cancel', () => devinApi.cancel(triage.id))}>
                <Icon name="stop" size={12} />
                Stop
              </Button>
            )}
            {!ACTIVE.has(triage.stage) && (
              <Button size="sm" variant="capsule" onClick={() => onStartAgain(triage)}>
                Start again with these details
              </Button>
            )}
          </div>
        </div>
        {error && (
          <p role="alert" className="mt-3 flex items-start gap-2 rounded-md bg-critical-tint p-3 text-caption text-critical">
            <Icon name="warning" size={14} className="mt-0.5 shrink-0" />
            {error}
          </p>
        )}
        {triage.stage === 'REVIEW' && (
          <p className="mt-3 rounded-md bg-warning-tint p-3 text-caption text-primary">
            Nothing has left this Mac yet. Open the files below to check what Devin will get: credentials are masked, but you know your
            data best. Then press Send to Devin.
          </p>
        )}
        {sendAgain && (
          <p className="mt-3 rounded-md bg-surface-secondary p-3 text-caption text-primary">
            The evidence is still on this Mac. Send again tries the same files without collecting them again.
          </p>
        )}
        {triage.stage === 'NEEDS_YOU' && (
          <p className="mt-3 rounded-md bg-warning-tint p-3 text-caption text-primary">
            {pending.length > 0
              ? 'Devin asked for more from the cluster. Approve or decline it below.'
              : 'Devin is waiting for you. Answer below, or in Devin.'}
          </p>
        )}
        {triage.guard && (
          <p className="mt-3 flex items-start gap-2 rounded-md bg-surface-secondary p-3 text-caption text-primary">
            <Icon name="info" size={14} className="mt-px shrink-0 text-warning" />
            {triage.guard}
          </p>
        )}
        {triage.delivery === 'inline' && (
          <p className="mt-3 flex items-start gap-2 rounded-md bg-surface-secondary p-3 text-caption text-primary">
            <Icon name="info" size={14} className="mt-px shrink-0 text-tertiary" />
            This connection does not allow file uploads, so the evidence went to Devin as messages: the most telling files first, as much
            as fits. Screenshots could not be sent.
          </p>
        )}
      </Card>

      {output && (
        <ResultCard output={output} prs={session?.pullRequests ?? []} patchUrl={output.patch ? devinApi.patchUrl(triage.id) : undefined} />
      )}

      {session && hasCluster && (
        <MoreEvidence
          triage={triage}
          requests={requests}
          busy={busy}
          onApprove={(id) => void act(`approve:${id}`, () => devinApi.approve(triage.id, id))}
          onDecline={(id) => void act(`decline:${id}`, () => devinApi.decline(triage.id, id))}
          onAutoCollect={(enabled) => void act('auto', () => devinApi.autoCollect(triage.id, enabled))}
          onCollect={(commands) => act('collect', () => devinApi.collect(triage.id, commands))}
        />
      )}

      {session && (
        <Card title="Message Devin">
          <textarea
            value={message}
            onChange={(e) => setMessage(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && (e.metaKey || e.ctrlKey)) void send()
            }}
            rows={2}
            placeholder={
              triage.stage === 'SUSPENDED' || triage.stage === 'DONE'
                ? 'A message wakes the session, for example: also check the PreProd values'
                : 'Answer Devin, or add something it should know'
            }
            className={`${INPUT} resize-y p-3 text-sm`}
          />
          <div className="mt-2 flex justify-end">
            <Button variant="primary" size="sm" disabled={!message.trim() || !!busy} onClick={() => void send()}>
              Send
              <Icon name="arrow-right" size={12} />
            </Button>
          </div>
        </Card>
      )}

      <Card title="What was gathered" action={<PlaybookBadge triage={triage} />}>
        {(triage.observations ?? []).length > 0 && (
          <div className="mb-4 rounded-md bg-surface-secondary p-3">
            <h4 className="text-caption font-medium text-secondary">What the app noticed while collecting</h4>
            <ul className="mt-1 list-disc space-y-0.5 pl-4 text-caption text-primary">
              {triage.observations.map((line, index) => (
                <li key={index} className="break-words">
                  {line}
                </li>
              ))}
            </ul>
          </div>
        )}
        <EvidenceList triage={triage} />
      </Card>

      <Card title="Timeline">
        <Timeline entries={triage.timeline} />
      </Card>
    </div>
  )
}

const REQUEST_STATUS: Record<EvidenceRequest['status'], string> = {
  PENDING: 'Waiting for you',
  RUNNING: 'Collecting…',
  SENT: 'Sent to Devin',
  DECLINED: 'Declined',
  FAILED: 'Failed',
}

interface MoreEvidenceProps {
  triage: DevinTriage
  requests: EvidenceRequest[]
  busy: string | null
  onApprove: (requestId: string) => void
  onDecline: (requestId: string) => void
  onAutoCollect: (enabled: boolean) => void
  onCollect: (commands: string[]) => Promise<boolean>
}

/**
 * The loop Copilot gets from its oc tool: Devin asks for more cluster output, the person approves
 * (or lets it run on its own inside the triage's namespace), the app collects it here and answers.
 */
function MoreEvidence({ triage, requests, busy, onApprove, onDecline, onAutoCollect, onCollect }: MoreEvidenceProps) {
  const [commands, setCommands] = useState('')
  const lines = commands
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
  const over = triage.stage === 'CANCELLED'
  const collect = async () => {
    if (lines.length === 0) return
    if (await onCollect(lines)) setCommands('')
  }
  return (
    <Card title="More from the cluster">
      <div className="space-y-4">
        <p className="text-caption text-tertiary">
          Devin cannot reach your cluster. When it needs more, it asks for read-only oc commands; they run here with your oc login and the
          output goes back to it, with credentials masked.
        </p>

        {requests.length > 0 && (
          <ul className="space-y-3">
            {requests.map((request) => {
              const waiting = request.status === 'PENDING'
              const runnable = request.commands.filter((command) => command.allowed).length
              return (
                <li key={request.id} className={cx('rounded-md px-3 py-2', waiting ? 'bg-warning-tint' : 'bg-surface-secondary')}>
                  <div className="flex items-center gap-2 text-caption font-medium text-secondary">
                    <Icon name={waiting ? 'warning' : 'wrench'} size={13} className={cx('shrink-0', waiting && 'text-warning')} />
                    <span className="min-w-0 flex-1">
                      {request.askedBy === 'devin' ? 'Devin asked' : 'You asked'} at {formatTime(request.askedAt)}
                    </span>
                    {request.status === 'RUNNING' && <StatusDot kind="muted" pulse />}
                    <span className="shrink-0 text-caption2 font-normal text-tertiary">{REQUEST_STATUS[request.status]}</span>
                  </div>
                  <ul className="mt-1.5 space-y-1 pl-[21px]">
                    {request.commands.map((command, index) => (
                      <li key={index}>
                        <code
                          className={cx(
                            'whitespace-pre-wrap break-all font-mono text-caption',
                            command.allowed ? 'text-primary' : 'text-tertiary line-through',
                          )}
                        >
                          {command.line}
                        </code>
                        {!command.allowed && <span className="block text-caption2 text-warning">Not run: {command.reason}</span>}
                        {command.allowed && !command.inScope && waiting && (
                          <span className="block text-caption2 text-warning">Looks outside this triage's namespace or cluster.</span>
                        )}
                        {command.file && (
                          <a
                            href={devinApi.evidenceUrl(triage.id, command.file)}
                            target="_blank"
                            rel="noreferrer"
                            className="block break-all font-mono text-caption2 text-accent hover:underline"
                          >
                            {command.file}
                            {command.ok === false ? ' (the command failed; the file holds its error)' : ''}
                          </a>
                        )}
                      </li>
                    ))}
                  </ul>
                  {request.note && !waiting && <p className="mt-1.5 break-words pl-[21px] text-caption2 text-tertiary">{request.note}</p>}
                  {waiting && (
                    <div className="mt-2 flex flex-wrap items-center gap-2 pl-[21px]">
                      <span className="mr-auto text-caption text-primary">
                        {runnable === 0
                          ? 'None of these can run. Decline to tell Devin.'
                          : `Run ${runnable === request.commands.length ? (runnable === 1 ? 'it' : 'them') : `the ${runnable} allowed`} and send the output to Devin?`}
                      </span>
                      <Button size="sm" variant="secondary" className="bg-surface" disabled={!!busy} onClick={() => onDecline(request.id)}>
                        Decline
                      </Button>
                      <Button size="sm" variant="primary" disabled={!!busy || runnable === 0} onClick={() => onApprove(request.id)}>
                        Approve
                      </Button>
                    </div>
                  )}
                </li>
              )
            })}
          </ul>
        )}

        {!over && (
          <>
            <Check checked={triage.autoCollect} onChange={(next) => !busy && !triage.guard && onAutoCollect(next)}>
              Run Devin's requests without asking me when they stay in namespace{' '}
              <span className="font-mono">{triage.request.cluster.namespace}</span>
              <span className="text-tertiary">
                {triage.guard
                  ? ' · not available here: this looks like production, so every request asks first'
                  : ' · read-only commands only; another namespace or cluster still asks'}
              </span>
            </Check>

            <div>
              <label htmlFor="more-commands" className="mb-1 block text-caption font-medium text-secondary">
                Send more yourself
              </label>
              <textarea
                id="more-commands"
                value={commands}
                onChange={(e) => setCommands(e.target.value)}
                rows={2}
                spellCheck={false}
                placeholder={'oc logs <pod> -c <container> --previous --tail 500\noc get configmap <name> -o yaml'}
                className={`${INPUT} resize-y p-3 font-mono text-caption`}
              />
              <div className="mt-2 flex flex-wrap items-center justify-between gap-2">
                <span className="text-caption2 text-tertiary">
                  One read-only oc command per line. The namespace and cluster of this triage are added for you.
                </span>
                <Button size="sm" disabled={lines.length === 0 || !!busy} onClick={() => void collect()}>
                  {busy === 'collect' ? 'Collecting…' : 'Collect and send'}
                </Button>
              </div>
            </div>
          </>
        )}
      </div>
    </Card>
  )
}

function ResultCard({ output, prs, patchUrl }: { output: TriageOutput; prs: { url: string; state?: string }[]; patchUrl?: string }) {
  const confidence = Math.max(0, Math.min(100, output.confidence ?? 0))
  const prUrls = Array.from(new Set([...prs.map((pr) => pr.url), ...(output.pull_request_url ? [output.pull_request_url] : [])]))
  return (
    <Card title="Diagnosis">
      <div className="space-y-4">
        {output.summary && <p className="text-subheadline font-medium text-primary">{output.summary}</p>}
        <div className="flex flex-wrap items-center gap-4">
          <div className="min-w-48 flex-1">
            <div className="flex justify-between text-caption text-secondary">
              <span>Confidence</span>
              <span className="font-medium text-primary">{confidence}%</span>
            </div>
            <div className="mt-1 h-1.5 overflow-hidden rounded-full bg-surface-secondary">
              <div
                className={cx('h-full rounded-full', confidence >= 70 ? 'bg-healthy' : confidence >= 40 ? 'bg-warning' : 'bg-critical')}
                style={{ width: `${confidence}%` }}
              />
            </div>
          </div>
          {output.category && (
            <span className="rounded-full border border-stroke-light px-2.5 py-1 text-caption text-secondary">
              {output.category}
              {output.fix_repo ? ` · ${output.fix_repo}` : ''}
            </span>
          )}
        </div>
        {output.root_cause && <Block label="Root cause" text={output.root_cause} />}
        {output.evidence && output.evidence.length > 0 && (
          <div>
            <h4 className="text-caption font-medium text-secondary">Evidence</h4>
            <ul className="mt-1 space-y-1">
              {output.evidence.map((line, index) => (
                <li key={index} className="rounded-sm bg-surface-tertiary px-2 py-1 font-mono text-caption2 text-primary">
                  {line}
                </li>
              ))}
            </ul>
          </div>
        )}
        {output.fix && <Block label="Fix" text={output.fix} />}
        {output.patch && patchUrl && (
          <div>
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h4 className="text-caption font-medium text-secondary">Change to apply yourself</h4>
              <a
                href={patchUrl}
                className="inline-flex items-center gap-1.5 rounded-md bg-surface-secondary px-3 py-1.5 text-caption font-medium text-primary hover:bg-stroke-light"
              >
                Download the patch
              </a>
            </div>
            <p className="mt-1 text-caption text-tertiary">
              Devin could not push this change. In Terminal, inside the repository{output.fix_repo ? ` ${output.fix_repo}` : ''}, run{' '}
              <code className="font-mono">git apply</code> with the downloaded file, then review and commit it.
            </p>
            <pre className="mt-2 max-h-64 overflow-auto whitespace-pre rounded-sm bg-surface-tertiary p-2 font-mono text-caption2 text-primary">
              {output.patch}
            </pre>
          </div>
        )}
        {output.verification && <Block label="How it was checked" text={output.verification} />}
        {output.needs_human && <Block label="Needs a person" text={output.needs_human} />}
        {prUrls.length > 0 && (
          <div className="flex flex-wrap gap-2">
            {prUrls.map((url) => (
              <a
                key={url}
                href={url}
                target="_blank"
                rel="noreferrer"
                className="inline-flex items-center gap-1.5 rounded-md bg-accent px-3 py-1.5 text-caption font-medium text-white hover:brightness-110"
              >
                Pull request {url.split('/').slice(-3).join('/')}
                <Icon name="arrow-right" size={12} />
              </a>
            ))}
          </div>
        )}
      </div>
    </Card>
  )
}

function Block({ label, text }: { label: string; text: string }) {
  return (
    <div>
      <h4 className="text-caption font-medium text-secondary">{label}</h4>
      <div className="mt-1 text-footnote text-primary">
        <Markdown text={text} />
      </div>
    </div>
  )
}

function PlaybookBadge({ triage }: { triage: DevinTriage }) {
  const playbook = triage.playbook
  if (playbook.source === 'NONE') return null
  const label = {
    PROVIDED: 'Your playbook',
    GENERATED: 'Generated playbook',
    REUSED: 'Generated playbook (reused)',
    INLINE: 'Playbook in the prompt',
    NONE: '',
  }[playbook.source]
  return (
    <span className="rounded-full border border-stroke-light px-2.5 py-0.5 text-caption2 text-secondary" title={playbook.note ?? playbook.playbookId}>
      {label}
    </span>
  )
}

const KIND_LABEL: Record<EvidenceItem['kind'], string> = {
  MANIFEST: 'Manifest',
  CLUSTER: 'Cluster',
  LOGS: 'Logs',
  REPOSITORY: 'Repository',
  IMAGE: 'Screenshot',
  BUNDLE: 'Bundle',
}

function EvidenceList({ triage }: { triage: DevinTriage }) {
  if (triage.evidence.length === 0) {
    return <p className="text-caption text-tertiary">{triage.stage === 'GATHERING' ? 'Collecting…' : 'Nothing was gathered.'}</p>
  }
  const sent = new Set(triage.attachments.map((attachment) => attachment.name))
  const inBundle = sent.has('triage-evidence.zip')
  const inline = triage.delivery === 'inline'
  const order: EvidenceItem['kind'][] = ['BUNDLE', 'MANIFEST', 'LOGS', 'CLUSTER', 'REPOSITORY', 'IMAGE']
  const items = [...triage.evidence].sort((a, b) => order.indexOf(a.kind) - order.indexOf(b.kind) || a.name.localeCompare(b.name))
  return (
    <ul className="divide-y divide-stroke-light">
      {items.map((item) => {
        // output collected after the start goes to Devin in a message, not in the first bundle
        const later = item.name.startsWith('more-')
        const text = item.kind === 'CLUSTER' || item.kind === 'LOGS' || item.kind === 'MANIFEST'
        const uploaded = sent.has(item.name) || (inBundle && text && !later)
        const asText = !uploaded && (later ? !!triage.session : inline && (text || item.kind === 'REPOSITORY'))
        return (
          <li key={item.name} className="flex items-start gap-3 py-2">
            <span className="mt-0.5 w-20 shrink-0 text-caption2 uppercase tracking-wide text-tertiary">{KIND_LABEL[item.kind]}</span>
            <div className="min-w-0 flex-1">
              <a
                href={devinApi.evidenceUrl(triage.id, item.name)}
                target="_blank"
                rel="noreferrer"
                className="break-all font-mono text-caption text-accent hover:underline"
              >
                {item.name}
              </a>
              <p className="text-caption text-secondary">
                {item.description}
                {!item.ok && <span className="text-warning"> · the command failed; the file holds its error</span>}
              </p>
            </div>
            <span className="shrink-0 text-caption2 text-tertiary">
              {formatBytes(item.bytes)}
              {uploaded ? ' · sent' : asText ? ' · sent as text' : ''}
            </span>
          </li>
        )
      })}
    </ul>
  )
}

const ENTRY_STYLE: Record<TimelineEntry['kind'], string> = {
  step: 'text-secondary',
  devin: 'text-primary',
  user: 'text-primary',
  warning: 'text-warning',
  error: 'text-critical',
}

function Timeline({ entries }: { entries: TimelineEntry[] }) {
  const end = useRef<HTMLLIElement>(null)
  const count = entries.length
  useEffect(() => {
    end.current?.scrollIntoView({ block: 'nearest' })
  }, [count])
  return (
    <ol className="max-h-[32rem] space-y-2 overflow-y-auto pr-1">
      {entries.map((entry, index) => (
        <li
          key={index}
          ref={index === count - 1 ? end : undefined}
          className={cx(
            'flex gap-3 text-footnote',
            ENTRY_STYLE[entry.kind],
            (entry.kind === 'devin' || entry.kind === 'user') && 'rounded-md bg-surface-tertiary p-3',
          )}
        >
          <span className="w-12 shrink-0 text-caption2 text-tertiary">{formatTime(entry.at)}</span>
          <div className="min-w-0 flex-1">
            {entry.kind === 'devin' && <span className="text-caption2 font-semibold uppercase tracking-wide text-accent">Devin</span>}
            {entry.kind === 'user' && <span className="text-caption2 font-semibold uppercase tracking-wide text-tertiary">You</span>}
            {entry.kind === 'devin' ? <Markdown text={entry.text} /> : <p className="break-words">{entry.text}</p>}
          </div>
        </li>
      ))}
    </ol>
  )
}

function firstLine(text: string): string {
  const line = text.split('\n').find((candidate) => candidate.trim()) ?? 'Triage'
  return line.length > 100 ? `${line.slice(0, 97)}…` : line
}
