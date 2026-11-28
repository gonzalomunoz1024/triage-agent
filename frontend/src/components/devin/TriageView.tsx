import { useEffect, useRef, useState } from 'react'
import { devinApi } from '../../lib/devinApi'
import { cx } from '../../lib/cx'
import type { DevinTriage, EvidenceItem, TimelineEntry, TriageOutput } from '../../types/devin'
import { Markdown } from '../Markdown'
import { Button } from '../ui/Button'
import { Card } from '../ui/Card'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { formatBytes, formatTime, INPUT } from './fields'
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
            {triage.error && session && (
              <Button size="sm" disabled={!!busy} onClick={() => void act('refresh', () => devinApi.refresh(triage.id))}>
                Check again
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
        {triage.stage === 'NEEDS_YOU' && (
          <p className="mt-3 rounded-md bg-warning-tint p-3 text-caption text-primary">
            Devin is waiting for you. Answer below, or in Devin.
          </p>
        )}
      </Card>

      {output && <ResultCard output={output} prs={session?.pullRequests ?? []} />}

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
        <EvidenceList triage={triage} />
      </Card>

      <Card title="Timeline">
        <Timeline entries={triage.timeline} />
      </Card>
    </div>
  )
}

function ResultCard({ output, prs }: { output: TriageOutput; prs: { url: string; state?: string }[] }) {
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
}

function EvidenceList({ triage }: { triage: DevinTriage }) {
  if (triage.evidence.length === 0) {
    return <p className="text-caption text-tertiary">{triage.stage === 'GATHERING' ? 'Collecting…' : 'Nothing was gathered.'}</p>
  }
  const sent = new Set(triage.attachments.map((attachment) => attachment.name))
  const inBundle = sent.has('triage-evidence.zip')
  const order: EvidenceItem['kind'][] = ['MANIFEST', 'LOGS', 'CLUSTER', 'REPOSITORY', 'IMAGE']
  const items = [...triage.evidence].sort((a, b) => order.indexOf(a.kind) - order.indexOf(b.kind) || a.name.localeCompare(b.name))
  return (
    <ul className="divide-y divide-stroke-light">
      {items.map((item) => {
        const uploaded = sent.has(item.name) || (inBundle && (item.kind === 'CLUSTER' || item.kind === 'LOGS' || item.kind === 'MANIFEST'))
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
              {uploaded && ' · sent'}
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
