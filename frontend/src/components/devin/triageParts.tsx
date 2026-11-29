import { useState } from 'react'
import { devinApi } from '../../lib/devinApi'
import { cx } from '../../lib/cx'
import type { DevinTriage, EvidenceCommand, EvidenceItem, EvidenceRequest, TriageOutput } from '../../types/devin'
import { Markdown } from '../Markdown'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { Check, formatBytes, formatTime, INPUT } from './fields'

/** The pieces a Devin session shows inside the chat: its requests, its evidence and its diagnosis. */

const REQUEST_STATUS: Record<EvidenceRequest['status'], string> = {
  PENDING: 'Waiting for you',
  RUNNING: 'Running…',
  SENT: 'Sent to Devin',
  DECLINED: 'Declined',
  FAILED: 'Failed',
}

/** What each kind of command is called. A kind this page does not know yet goes by its own name. */
const COMMAND_KIND: Record<string, string> = {
  oc: 'Read-only oc',
  shell: 'Shell command',
}

/** Why a command asks, for one saved before commands said so themselves. */
function whyItAsks(command: EvidenceCommand): string {
  if (command.riskReason) return command.riskReason
  return command.inScope ? "It only reads, inside this session's namespace" : "It looks outside this session's namespace or cluster"
}

interface RequestProps {
  triage: DevinTriage
  request: EvidenceRequest
  busy: boolean
  onApprove: () => void
  onDecline: () => void
}

/**
 * Devin asked this Mac to run something, or the person ran something for it: the commands, what
 * kind each is, whether it may run and why it asks, and the answer. It is the same question an
 * agent in VS Code asks before a command runs.
 */
export function RequestCard({ triage, request, busy, onApprove, onDecline }: RequestProps) {
  const waiting = request.status === 'PENDING'
  const runnable = request.commands.filter((command) => command.allowed).length
  return (
    <section
      aria-label={waiting ? 'Approval needed' : 'More from this Mac'}
      className={cx('rounded-md px-3 py-2', waiting ? 'bg-warning-tint' : 'bg-surface-secondary')}
    >
      <div className="flex items-center gap-2 text-caption font-medium text-secondary">
        <Icon name={waiting ? 'warning' : 'wrench'} size={13} className={cx('shrink-0', waiting && 'text-warning')} />
        <span className="min-w-0 flex-1">
          {request.askedBy === 'devin' ? 'Devin asked this Mac to run' : 'You ran on this Mac'} at {formatTime(request.askedAt)}
        </span>
        {request.status === 'RUNNING' && <StatusDot kind="muted" pulse />}
        <span className="shrink-0 text-caption2 font-normal text-tertiary">{REQUEST_STATUS[request.status]}</span>
      </div>
      <ul className="mt-1.5 space-y-1.5 pl-[21px]">
        {request.commands.map((command, index) => {
          // a command that always asks is the one to read before approving
          const alwaysAsks = command.allowed && command.risk === 'always_ask'
          return (
            <li key={index} data-command-kind={command.kind}>
              <code className={cx('whitespace-pre-wrap break-all font-mono text-caption', command.allowed ? 'text-primary' : 'text-tertiary line-through')}>
                {command.line}
              </code>
              <span className={cx('block text-caption2', alwaysAsks && waiting ? 'text-warning' : 'text-tertiary')}>
                {COMMAND_KIND[command.kind] ?? command.kind}
                {command.allowed && waiting && ` · ${whyItAsks(command)}`}
                {alwaysAsks && waiting && ' · always asks you'}
              </span>
              {!command.allowed && <span className="block text-caption2 text-warning">Not run: {command.reason}</span>}
              {command.file && (
                <a
                  href={devinApi.evidenceUrl(triage.id, command.file)}
                  target="_blank"
                  rel="noreferrer"
                  className="block break-all font-mono text-caption2 text-accent hover:underline"
                >
                  {command.file}
                  {command.ok === false
                    ? command.kind === 'oc'
                      ? ' (the command failed; the file holds its error)'
                      : ' (it ended with an error or was stopped; the file says which)'
                    : ''}
                </a>
              )}
            </li>
          )
        })}
      </ul>
      {request.note && !waiting && <p className="mt-1.5 break-words pl-[21px] text-caption2 text-tertiary">{request.note}</p>}
      {waiting && (
        <div className="mt-2 flex flex-wrap items-center gap-2 pl-[21px]">
          <span className="mr-auto text-caption text-primary">
            {runnable === 0
              ? 'None of these can run. Decline to tell Devin.'
              : `Run ${runnable === request.commands.length ? (runnable === 1 ? 'it' : 'them') : `the ${runnable} allowed`} here and send the output to Devin?`}
          </span>
          <Button size="sm" variant="secondary" className="bg-surface" disabled={busy} onClick={onDecline}>
            Decline
          </Button>
          <Button size="sm" variant="primary" disabled={busy || runnable === 0} onClick={onApprove}>
            Approve
          </Button>
        </div>
      )}
    </section>
  )
}

interface MoreProps {
  triage: DevinTriage
  busy: boolean
  /** the settings let Devin ask for commands in a shell, not only for read-only oc commands */
  shellCommands: boolean
  onAutoCollect: (enabled: boolean) => void
  onAutoRun: (enabled: boolean) => void
  onCollect: (commands: string[]) => Promise<boolean>
}

const GUARDED = ' · not available here: this looks like production, so every request asks first'

/** What Devin may run on this Mac without asking, and running something for it without being asked. */
export function MoreFromThisMac({ triage, busy, shellCommands, onAutoCollect, onAutoRun, onCollect }: MoreProps) {
  const [commands, setCommands] = useState('')
  const namespace = triage.request.cluster?.namespace
  const lines = commands
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)
  const collect = async () => {
    if (lines.length === 0) return
    if (await onCollect(lines)) setCommands('')
  }
  return (
    <div className="space-y-3">
      <p className="text-caption text-tertiary">
        Devin works in its own machines. It cannot reach your cluster, your network or the repositories on this Mac, so when it needs
        more it asks this Mac to run a command. The command runs here and what it prints goes back to Devin, with credentials masked.
        Every request asks you first unless a switch below is on.
      </p>
      {namespace && (
        <Check checked={triage.autoCollect} onChange={(next) => !busy && !triage.guard && onAutoCollect(next)}>
          Run read-only oc commands without asking me when they stay in namespace <span className="font-mono">{namespace}</span>
          <span className="text-tertiary">{triage.guard ? GUARDED : ' · another namespace or cluster still asks'}</span>
        </Check>
      )}
      {shellCommands ? (
        <Check checked={triage.autoRun} onChange={(next) => !busy && !triage.guard && onAutoRun(next)}>
          Run other commands without asking me
          <span className="text-tertiary">
            {triage.guard
              ? GUARDED
              : ' · they run in a shell in your repository workspace, with your own rights; one that deletes, pushes, changes a cluster, sends data out or reads credentials still asks'}
          </span>
        </Check>
      ) : (
        <p className="text-caption2 text-tertiary">
          Other commands are switched off in the settings (<span className="font-mono">triage.devin.commands.shell</span>), so Devin can ask for
          read-only oc commands only.
        </p>
      )}
      <div>
        <label htmlFor="more-commands" className="mb-1 block text-caption font-medium text-secondary">
          Run something for Devin yourself
        </label>
        <textarea
          id="more-commands"
          value={commands}
          onChange={(e) => setCommands(e.target.value)}
          rows={shellCommands ? 3 : 2}
          spellCheck={false}
          placeholder={
            'oc logs <pod> -c <container> --previous --tail 500' +
            (shellCommands ? '\ngrep -rn "<text>" <repository>/\ncurl -sS -i --max-time 20 https://<host>/<path>' : '\noc get configmap <name> -o yaml')
          }
          className={`${INPUT} resize-y p-3 font-mono text-caption`}
        />
        <div className="mt-2 flex flex-wrap items-start justify-between gap-2">
          <span className="min-w-0 flex-1 basis-64 text-caption2 text-tertiary">
            {shellCommands
              ? 'One command per line. A line that starts with oc, or with an oc word such as get or logs, is a read-only oc command, and the namespace and cluster of this session are added for you. Any other line runs in a shell in your repository workspace. What you type here runs without asking again.'
              : 'One read-only oc command per line. The namespace and cluster of this session are added for you.'}
          </span>
          <Button size="sm" disabled={lines.length === 0 || busy} onClick={() => void collect()}>
            {busy ? 'Running…' : 'Run and send'}
          </Button>
        </div>
      </div>
    </div>
  )
}

export function ResultCard({ output, prs, patchUrl }: { output: TriageOutput; prs: { url: string; state?: string }[]; patchUrl?: string }) {
  const confidence = Math.max(0, Math.min(100, output.confidence ?? 0))
  const prUrls = Array.from(new Set([...prs.map((pr) => pr.url), ...(output.pull_request_url ? [output.pull_request_url] : [])]))
  return (
    <section aria-label="Diagnosis" className="rounded-lg border border-stroke-light bg-surface p-5 shadow-card">
      <h2 className="mb-3 flex items-center gap-2 text-footnote font-semibold uppercase tracking-wide text-tertiary">
        <Icon name="flag" size={13} /> Diagnosis
      </h2>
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
            <pre className="mt-2 max-h-64 overflow-auto whitespace-pre rounded-sm bg-surface-tertiary p-2 font-mono text-code text-primary">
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
    </section>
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

export function PlaybookBadge({ triage }: { triage: DevinTriage }) {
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
  COMMAND: 'Command',
  REPOSITORY: 'Repository',
  IMAGE: 'Screenshot',
  BUNDLE: 'Bundle',
}

export function EvidenceList({ triage }: { triage: DevinTriage }) {
  if (triage.evidence.length === 0) {
    return <p className="text-caption text-tertiary">{triage.stage === 'GATHERING' ? 'Collecting…' : 'Nothing was gathered.'}</p>
  }
  const sent = new Set(triage.attachments.map((attachment) => attachment.name))
  // a picture this connection took only as a smaller copy
  const smaller = new Map(triage.attachments.flatMap((attachment) => (attachment.sentAs ? [[attachment.name, attachment] as const] : [])))
  const inBundle = sent.has('triage-evidence.zip')
  const inline = triage.delivery === 'inline'
  const order: EvidenceItem['kind'][] = ['BUNDLE', 'MANIFEST', 'LOGS', 'CLUSTER', 'COMMAND', 'REPOSITORY', 'IMAGE']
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
              {smaller.has(item.name)
                ? ` · sent as a smaller copy (${formatBytes(smaller.get(item.name)!.bytes)})`
                : uploaded
                  ? ' · sent'
                  : asText
                    ? ' · sent as text'
                    : ''}
            </span>
          </li>
        )
      })}
    </ul>
  )
}
