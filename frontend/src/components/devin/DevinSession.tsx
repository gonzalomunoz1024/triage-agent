import { useState, type ReactNode } from 'react'
import { devinApi } from '../../lib/devinApi'
import { took } from '../../lib/runs'
import type { DevinTriage, EvidenceRequest, TimelineEntry } from '../../types/devin'
import type { RunImage } from '../../types/triage'
import { Bubble } from '../chat/Bubble'
import { Pictures } from '../chat/Pictures'
import { Thread } from '../chat/Thread'
import { Work } from '../chat/Work'
import { Markdown } from '../Markdown'
import { Chip } from '../prompt/parts'
import { Button, IconButton } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'
import { DevinLive } from './DevinLive'
import { formatBytes, formatTime } from './fields'
import { ACTIVE, STAGE } from './stage'
import { EvidenceList, MoreFromThisMac, PlaybookBadge, RequestCard, ResultCard } from './triageParts'

interface Props {
  triage: DevinTriage
  /** the box the person carries the session on with */
  composer: ReactNode
  /** the app is pointed at a stand-in, not at Devin */
  testMode: boolean
  /** the settings let Devin ask this Mac for commands in a shell, not only for read-only oc commands */
  shellCommands: boolean
  /** the button that brings the sidebar back, while it is out of sight */
  menu?: ReactNode
  onChange: (triage: DevinTriage) => void
  /** starts a new session from what this one was asked */
  onStartAgain: (triage: DevinTriage) => void
}

/** One thing in the conversation, in the order it happened. */
type Part =
  | { kind: 'work'; key: string; entries: TimelineEntry[]; ms: number }
  | { kind: 'devin'; key: string; text: string }
  | { kind: 'activity'; key: string; entries: TimelineEntry[] }
  | { kind: 'user'; key: string; text: string; files: string[] }
  | { kind: 'request'; key: string; request: EvidenceRequest }

const QUIET = new Set<TimelineEntry['kind']>(['step', 'warning', 'error'])

/** A longer pause between two steps is the app waiting, on the person or on Devin, and not work. */
const IDLE_MS = 60_000

/**
 * The session as a chat: Devin's and the person's messages stay as they are, the app's own steps
 * between them fold into one line, and a request to run something on this Mac sits where it was made.
 */
function conversation(triage: DevinTriage): Part[] {
  const timed: Array<{ at: number; order: number; entry?: TimelineEntry; request?: EvidenceRequest }> = []
  triage.timeline.forEach((entry, order) => {
    // the failure is shown once, at the end, where it can be acted on
    if (entry.kind === 'error' && entry.text === triage.error) return
    timed.push({ at: Date.parse(entry.at), order, entry })
  })
  ;(triage.requests ?? []).forEach((request, index) => timed.push({ at: Date.parse(request.askedAt), order: triage.timeline.length + index, request }))
  timed.sort((a, b) => a.at - b.at || a.order - b.order)

  const parts: Part[] = []
  let before = 0
  for (const { at, order, entry, request } of timed) {
    if (request) {
      parts.push({ kind: 'request', key: `request-${request.id}`, request })
    } else if (entry && QUIET.has(entry.kind)) {
      const open = parts[parts.length - 1]
      if (open?.kind === 'work') {
        open.entries.push(entry)
        if (at - before < IDLE_MS) open.ms += at - before
      } else {
        parts.push({ kind: 'work', key: `work-${order}`, entries: [entry], ms: 0 })
      }
      before = at
    } else if (entry?.kind === 'progress') {
      // the steps Devin started, in the order it started them: one short list until something else happens
      const open = parts[parts.length - 1]
      if (open?.kind === 'activity') open.entries.push(entry)
      else parts.push({ kind: 'activity', key: `activity-${order}`, entries: [entry] })
    } else if (entry) {
      if (entry.kind === 'user') parts.push({ kind: 'user', key: `said-${order}`, text: entry.text, files: entry.files ?? [] })
      else parts.push({ kind: 'devin', key: `said-${order}`, text: entry.text })
    }
  }
  return parts
}

/** What a screenshot was called where the person had it: the app keeps that in brackets after what it says about it. */
const GIVEN_NAME = /\(([^()]+)\)$/
/** A screenshot that came with the message that started the session. */
const FROM_THE_START = 'Screenshot from the user'

/** The gathered screenshots of these names, as pictures under a message. */
function pictures(triage: DevinTriage, names: string[]): RunImage[] {
  return names.flatMap((name) => {
    const item = triage.evidence.find((candidate) => candidate.name === name && candidate.kind === 'IMAGE')
    // Devin has it under the name the app gave it, so that is what is said under it; the name the
    // file had on this Mac is what the picture is called when pointed at
    return item ? [{ name: GIVEN_NAME.exec(item.description)?.[1] ?? name, src: devinApi.evidenceUrl(triage.id, name), caption: name }] : []
  })
}

const ENTRY_TONE: Record<TimelineEntry['kind'], string> = {
  step: 'text-secondary',
  devin: 'text-primary',
  progress: 'text-secondary',
  user: 'text-primary',
  warning: 'text-warning',
  error: 'text-critical',
}

const LINK = /(https?:\/\/[^\s<>"')\]]+)/

/** A line of the app's own, with the addresses in it as links: the session in Devin, a pull request. */
function Linked({ text }: { text: string }) {
  const pieces = text.split(LINK)
  if (pieces.length === 1) return <>{text}</>
  return (
    <>
      {pieces.map((piece, index) => {
        if (index % 2 === 0) return piece
        // a full stop that ends the sentence is not part of the address
        const address = piece.replace(/[.,;:]+$/, '')
        return (
          <span key={index}>
            <a href={address} target="_blank" rel="noreferrer" className="break-all text-accent underline-offset-2 hover:underline">
              {address}
            </a>
            {piece.slice(address.length)}
          </span>
        )
      })}
    </>
  )
}

function firstLine(text: string): string {
  const line = text.split('\n').find((candidate) => candidate.trim()) ?? 'Screenshot only'
  return line.length > 100 ? `${line.slice(0, 97)}…` : line
}

/** A session with Devin, in the same window as a session with any other agent. */
export function DevinSession({ triage, composer, testMode, shellCommands, menu, onChange, onStartAgain }: Props) {
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const stage = STAGE[triage.stage]
  const session = triage.session
  const reported = session?.structuredOutput
  // while Devin works, its structured output holds its plan and not yet an answer
  const planOpen = (triage.progress?.steps ?? []).some((step) => step.status === 'pending' || step.status === 'in_progress')
  const output = reported && (reported.root_cause?.trim() || (reported.summary?.trim() && !planOpen)) ? reported : undefined
  const active = ACTIVE.has(triage.stage)
  // while Devin has the session, the card above the reply box says where it stands and links to it
  const followed = !!session && (triage.stage === 'STARTING' || triage.stage === 'RUNNING' || triage.stage === 'NEEDS_YOU')
  // the evidence is still on this Mac, so a send that failed can be tried again without gathering again
  const sendAgain = triage.stage === 'FAILED' && !session && triage.evidence.length > 0
  // evidence messages that could not be sent when the session started
  const missing = triage.unsent?.length ?? 0
  const hasCluster = !!triage.request.cluster?.namespace
  const parts = conversation(triage)
  const lastPart = parts[parts.length - 1]
  // the app's own stages: what it does is in the last folded line
  const appAtWork = triage.stage === 'GATHERING' || triage.stage === 'UPLOADING' || triage.stage === 'STARTING'
  const bytes = triage.evidence.reduce((sum, item) => sum + item.bytes, 0)
  const picturesNotSent = triage.evidence.filter((item) => item.kind === 'IMAGE' && !triage.attachments.some((sent) => sent.name === item.name)).length
  const { repos, cluster, skills, images } = triage.request
  // the screenshots the session began with, once the app has them as files
  const opening = pictures(
    triage,
    triage.evidence.filter((item) => item.kind === 'IMAGE' && item.description.startsWith(FROM_THE_START)).map((item) => item.name),
  )

  const act = async (name: string, action: () => Promise<DevinTriage>) => {
    setBusy(name)
    setError(null)
    try {
      onChange(await action())
      return true
    } catch (failure) {
      setError((failure as Error).message)
      return false
    } finally {
      setBusy(null)
    }
  }

  const gathered = (
    <>
      {(triage.observations ?? []).length > 0 && (
        <div className="rounded-md bg-surface-secondary p-3">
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
    </>
  )

  return (
    <Thread
      // the app starts Devin's title with "Triage:", which says nothing in a list of triages
      title={session?.title?.replace(/^Triage:\s*/, '') ?? firstLine(triage.request.issue)}
      menu={menu}
      status={
        <>
          <StatusDot kind={stage.dot} pulse={stage.pulse} className="h-1.5 w-1.5" />
          <span className="truncate">
            Devin · {stage.short}
            {session && session.acusConsumed > 0 ? ` · ${session.acusConsumed.toFixed(1)} ACUs` : ''}
          </span>
          {testMode && <span className="rounded-full bg-warning-tint px-1.5 font-medium text-warning">test mode</span>}
        </>
      }
      actions={
        <>
          {session?.url && (
            <a
              href={session.url}
              target="_blank"
              rel="noreferrer"
              className="inline-flex items-center gap-1.5 rounded-full border border-stroke-light px-3 py-1.5 text-caption text-secondary transition-colors hover:bg-surface-secondary hover:text-primary"
            >
              Open in Devin
              <Icon name="external" size={12} />
            </a>
          )}
          {session && triage.stage !== 'CANCELLED' && (
            <IconButton label={busy === 'refresh' ? 'Checking…' : 'Check again'} disabled={!!busy} onClick={() => void act('refresh', () => devinApi.refresh(triage.id))}>
              <Icon name="refresh" size={15} />
            </IconButton>
          )}
          {!active && triage.stage !== 'REVIEW' && (
            <Button size="sm" variant="capsule" onClick={() => onStartAgain(triage)}>
              Start again
            </Button>
          )}
        </>
      }
      picked={
        repos.length > 0 || hasCluster ? (
          <>
            {repos.map((repo) => (
              <Chip
                key={`repo:${repo.repo}`}
                tone="outline"
                icon={<Icon name="branch" size={12} />}
                title={`${repo.role === 'DEPLOY' ? 'Deploy' : 'Code'} repository. ${repo.devinHasAccess ? 'Devin clones it itself.' : 'Sent from this Mac.'}`}
              >
                <span className="truncate">{repo.repo.split('/').pop()}</span>
                {repo.branch && <span className="truncate font-mono text-caption2 font-normal opacity-70">{repo.branch}</span>}
              </Chip>
            ))}
            {hasCluster && (
              <Chip tone="outline" icon={<Icon name="cube" size={12} />} title={cluster.environment ?? 'Where the evidence comes from'}>
                {cluster.context && <span className="truncate">{cluster.context}</span>}
                <span className="truncate font-mono text-caption2 font-normal opacity-70">{cluster.namespace}</span>
              </Chip>
            )}
          </>
        ) : undefined
      }
      composer={composer}
      size={parts.filter((part) => part.kind === 'user').length}
      progress={triage.timeline.length + (triage.requests?.length ?? 0) + triage.evidence.length}
    >
      <article className="animate-fade-in space-y-4">
        <Bubble
          text={triage.request.issue || 'See the screenshots.'}
          below={
            (skills?.length ?? 0) + images.length > 0 || triage.playbook.source !== 'NONE' ? (
              <>
                {opening.length > 0 && <Pictures images={opening} />}
                <p className="flex max-w-[85%] flex-wrap items-center justify-end gap-1.5" aria-label="Sent with this message">
                  {(skills ?? []).map((skill) => (
                    <span key={skill.name} className="inline-flex items-center gap-1 rounded-full bg-accent-tint px-2 py-0.5 text-caption2 font-medium text-accent">
                      <Icon name="spark" size={10} />
                      {skill.name}
                    </span>
                  ))}
                  {/* until the screenshots are gathered there are only their names to show */}
                  {opening.length === 0 &&
                    images.map((image) => (
                      <span key={image.name} className="inline-flex items-center gap-1 rounded-full bg-surface-secondary px-2 py-0.5 text-caption text-secondary">
                        <Icon name="image" size={10} />
                        {image.name}
                      </span>
                    ))}
                  <PlaybookBadge triage={triage} />
                </p>
              </>
            ) : undefined
          }
        />

        <div className="space-y-3" aria-live="polite">
          {parts.map((part, index) => {
            const last = part === lastPart
            switch (part.kind) {
              case 'work': {
                const going = last && appAtWork
                const warnings = part.entries.filter((entry) => entry.kind !== 'step').length
                const first = index === 0
                return (
                  <div key={part.key} className="space-y-3">
                    <Work
                      label={going ? stage.label : `Worked for ${took(part.ms)}`}
                      detail={`${part.entries.length} step${part.entries.length === 1 ? '' : 's'}${warnings > 0 ? ` · ${warnings} to read` : ''}`}
                      live={going}
                      attention={part.entries.some((entry) => entry.kind === 'error')}
                    >
                      <ol className="space-y-1">
                        {part.entries.map((entry, line) => (
                          <li key={line} className={`break-words text-footnote ${ENTRY_TONE[entry.kind]}`}>
                            <Linked text={entry.text} />
                          </li>
                        ))}
                      </ol>
                    </Work>
                    {first && triage.evidence.length > 0 && triage.stage !== 'REVIEW' && triage.stage !== 'GATHERING' && (
                      <Work label="What was gathered" detail={`${triage.evidence.length} file${triage.evidence.length === 1 ? '' : 's'}, ${formatBytes(bytes)}`}>
                        {gathered}
                      </Work>
                    )}
                  </div>
                )
              }
              case 'devin':
                return (
                  <div key={part.key} className="text-prose text-primary">
                    <Markdown text={part.text} />
                  </div>
                )
              case 'activity':
                return (
                  <ol key={part.key} aria-label="What Devin started" className="space-y-1 border-l border-stroke-light pl-3.5">
                    {part.entries.map((entry, line) => (
                      <li key={line} className="flex items-baseline gap-2 text-footnote text-secondary">
                        <time dateTime={entry.at} className="shrink-0 text-caption tabular-nums text-tertiary">
                          {formatTime(entry.at)}
                        </time>
                        <span className="min-w-0 break-words">Devin started: {entry.text}</span>
                      </li>
                    ))}
                  </ol>
                )
              case 'user':
                return <Bubble key={part.key} text={part.text} below={part.files.length > 0 ? <Pictures images={pictures(triage, part.files)} /> : undefined} />
              case 'request':
                return (
                  <RequestCard
                    key={part.key}
                    triage={triage}
                    request={part.request}
                    busy={!!busy}
                    onApprove={() => void act(`approve:${part.request.id}`, () => devinApi.approve(triage.id, part.request.id))}
                    onDecline={() => void act(`decline:${part.request.id}`, () => devinApi.decline(triage.id, part.request.id))}
                  />
                )
            }
          })}

          {triage.stage === 'REVIEW' && (
            <section aria-label="Review before sending" className="rounded-lg border border-warning/40 bg-warning-tint p-4">
              <div className="flex items-start gap-2.5">
                <Icon name="warning" size={16} className="mt-0.5 shrink-0 text-warning" />
                <div className="min-w-0 flex-1 space-y-3">
                  <div>
                    <p className="text-prose font-medium text-primary">Ready for your review. Nothing has left this Mac yet.</p>
                    <p className="mt-1 text-footnote text-secondary">
                      Open the files to check what Devin will get: credentials are masked, but you know your data best.
                    </p>
                  </div>
                  {triage.guard && <p className="text-caption text-primary">{triage.guard}</p>}
                  <div className="rounded-md bg-surface p-3">{gathered}</div>
                  <div className="flex flex-wrap justify-end gap-2">
                    <Button size="sm" variant="secondary" className="bg-surface" disabled={!!busy} onClick={() => void act('cancel', () => devinApi.cancel(triage.id))}>
                      Do not send
                    </Button>
                    <Button size="sm" variant="primary" disabled={!!busy} onClick={() => void act('launch', () => devinApi.launch(triage.id))}>
                      Send to Devin
                    </Button>
                  </div>
                </div>
              </div>
            </section>
          )}

          <DevinLive triage={triage} busy={!!busy} onCheck={() => void act('refresh', () => devinApi.refresh(triage.id))} />

          {output && <ResultCard output={output} prs={session?.pullRequests ?? []} patchUrl={output.patch ? devinApi.patchUrl(triage.id) : undefined} />}

          {triage.error && (
            <p role="alert" className="flex items-start gap-2 rounded-md bg-critical-tint p-3 text-caption text-primary">
              <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
              <span className="min-w-0 break-words">{triage.error}</span>
            </p>
          )}
          {missing > 0 && session && (
            <div data-missing-evidence={missing} className="flex flex-wrap items-center justify-between gap-2 rounded-md bg-surface-secondary p-3 text-caption text-primary">
              <span className="min-w-0 flex-1">
                {missing === 1
                  ? 'One evidence message did not reach Devin, so Devin may be waiting for it. It is kept on this Mac.'
                  : `${missing} evidence messages did not reach Devin, so Devin may be waiting for them. They are kept on this Mac.`}
              </span>
              <Button size="sm" variant="primary" disabled={!!busy} onClick={() => void act('missing', () => devinApi.sendMissing(triage.id))}>
                {busy === 'missing' ? 'Sending…' : missing === 1 ? 'Send it now' : 'Send them now'}
              </Button>
            </div>
          )}
          {sendAgain && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-md bg-surface-secondary p-3 text-caption text-primary">
              <span>The evidence is still on this Mac. Send again tries the same files without collecting them again.</span>
              <Button size="sm" variant="primary" disabled={!!busy} onClick={() => void act('launch', () => devinApi.launch(triage.id))}>
                Send again
              </Button>
            </div>
          )}
          {error && (
            <p role="alert" className="flex items-start gap-2 rounded-md bg-critical-tint p-3 text-caption text-primary">
              <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
              <span className="min-w-0 break-words">{error}</span>
            </p>
          )}
          {triage.guard && triage.stage !== 'REVIEW' && (
            <p className="flex items-start gap-2 text-caption text-tertiary">
              <Icon name="info" size={12} className="mt-px shrink-0" />
              {triage.guard}
            </p>
          )}
          {triage.delivery === 'inline' && (
            <p className="flex items-start gap-2 text-caption text-tertiary">
              <Icon name="info" size={12} className="mt-px shrink-0" />
              {/* why each file was refused is in the steps above: this only says what followed from it */}
              {triage.attachments.length === 0 ? 'No file could be uploaded on this connection' : 'Not everything could be uploaded on this connection'}
              , so evidence went to Devin as messages: the most telling files first, as much as fits. The steps above say why.
              {picturesNotSent > 0 && ` ${picturesNotSent === 1 ? 'One screenshot' : `${picturesNotSent} screenshots`} could not be sent.`}
            </p>
          )}

          {/* with no namespace and shell commands switched off there is nothing this Mac could run for Devin */}
          {session && (hasCluster || shellCommands) && triage.stage !== 'CANCELLED' && (
            <Work label="What Devin may run on this Mac" detail="let its requests run without asking, or run something for it yourself">
              <MoreFromThisMac
                triage={triage}
                busy={!!busy}
                shellCommands={shellCommands}
                onAutoCollect={(enabled) => void act('auto', () => devinApi.autoCollect(triage.id, enabled))}
                onAutoRun={(enabled) => void act('auto', () => devinApi.autoRun(triage.id, enabled))}
                onCollect={(commands) => act('collect', () => devinApi.collect(triage.id, commands))}
              />
            </Work>
          )}

          <p className="flex flex-wrap items-center gap-x-1.5 gap-y-1 text-caption text-tertiary">
            <span>{stage.label}</span>
            <span>· Devin</span>
            {!followed && triage.stageNote && triage.stageNote !== stage.label && <span className="min-w-0 truncate">· {triage.stageNote}</span>}
            {!followed && session?.url && (
              <a href={session.url} target="_blank" rel="noreferrer" className="inline-flex items-center gap-1 text-accent underline-offset-2 hover:underline">
                · Open the session in Devin
                <Icon name="external" size={10} />
              </a>
            )}
            {testMode && <span className="rounded-full bg-warning-tint px-2 py-0.5 font-medium text-warning">test mode</span>}
          </p>
        </div>
      </article>
    </Thread>
  )
}
