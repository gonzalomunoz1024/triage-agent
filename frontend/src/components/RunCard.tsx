import { answerText, pendingApprovals } from '../hooks/usePromptRuns'
import { guideFor } from '../lib/agents'
import type { PromptEvent, Run } from '../types/triage'
import { cx } from '../lib/cx'
import { Markdown } from './Markdown'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'
import { StatusDot } from './ui/StatusDot'

type Of<T extends PromptEvent['type']> = Extract<PromptEvent, { type: T }>

function find<T extends PromptEvent['type']>(run: Run, type: T): Of<T> | undefined {
  return run.events.find((event): event is Of<T> => event.type === type)
}

function StatusLine({ run }: { run: Run }) {
  const done = find(run, 'done')
  const error = find(run, 'error')
  if (error) {
    return (
      <span className="flex items-center gap-1.5 text-caption text-critical">
        <StatusDot kind="error" /> {error.code === 'cancelled' ? 'Stopped' : 'Failed'}
      </span>
    )
  }
  if (done) {
    const seconds = done.durationMs == null ? '' : ` in ${(done.durationMs / 1000).toFixed(1)} s`
    return (
      <span className="flex items-center gap-1.5 text-caption text-secondary">
        <StatusDot kind="ok" /> Answered by {done.model}
        {seconds}
      </span>
    )
  }
  if (pendingApprovals(run).length > 0) {
    return (
      <span className="flex items-center gap-1.5 text-caption font-medium text-warning">
        <StatusDot kind="warning" pulse /> Waiting for your approval
      </span>
    )
  }
  return (
    <span className="flex items-center gap-1.5 text-caption text-secondary">
      <StatusDot kind="muted" pulse /> {run.state === 'sending' ? 'Sending to VS Code' : `${actor(run)} is answering`}
    </span>
  )
}

/** Who is on the other end, as the page names it. */
function actor(run: Run): string {
  return run.testMode ? `The fake ${run.agent.label}` : run.agent.label
}

interface Step {
  call: Of<'tool_call'>
  result?: Of<'tool_result'>
  /** the app asked the person whether this call may run */
  asked?: Of<'approval_requested'>
  /** how that question, or auto-run, was settled */
  settled?: Of<'approval_resolved'>
}

/** Each tool call with what happened to it. A call without a result is waiting or still running. */
function steps(run: Run): Step[] {
  const byCall = new Map<string, Omit<Step, 'call'>>()
  const entry = (callId: string) => {
    let found = byCall.get(callId)
    if (!found) byCall.set(callId, (found = {}))
    return found
  }
  for (const event of run.events) {
    if (event.type === 'tool_result') entry(event.callId).result = event
    else if (event.type === 'approval_requested') entry(event.callId).asked = event
    else if (event.type === 'approval_resolved') entry(event.callId).settled = event
  }
  return run.events
    .filter((event): event is Of<'tool_call'> => event.type === 'tool_call')
    .map((call) => ({ call, ...byCall.get(call.callId) }))
}

const COMMAND_TOOLS = new Set(['run_oc', 'triage_run_command'])

/** The command line for the tools that run one; the tool name for anything else. */
function describeCall(call: Of<'tool_call'>): { command: boolean; text: string } {
  if (call.name === 'triage_run_command' && typeof call.input.command === 'string') {
    return { command: true, text: call.input.command }
  }
  const args = call.input.args ?? call.input.command
  if (call.name === 'run_oc' && (Array.isArray(args) || typeof args === 'string')) {
    const words = Array.isArray(args) ? args.map(String) : [args]
    const line = words.map((word) => (/[\s'"]/.test(word) && Array.isArray(args) ? `'${word}'` : word)).join(' ')
    return { command: true, text: /^(oc|kubectl)\b/.test(line) ? line : `oc ${line}` }
  }
  if (call.name === 'use_repo') {
    const repo = call.input.repo ?? call.input.url ?? call.input.name
    const branch = typeof call.input.branch === 'string' && call.input.branch ? `, branch ${call.input.branch}` : ''
    if (typeof repo === 'string') return { command: false, text: `use_repo ${repo}${branch}${call.input.update === true ? ', update' : ''}` }
  }
  return { command: false, text: call.name }
}

/** Command tools repeat the command on the first line of their output; the header already shows it. */
function body(step: Step): string {
  const output = (step.result?.output ?? '').trim()
  return COMMAND_TOOLS.has(step.call.name) ? output.replace(/^\$ .*\n?/, '').trim() : output
}

const OUTCOME_LABEL = { ok: '', failed: 'failed', blocked: 'blocked', denied: 'denied' } as const

/** A small grey note on how a call came to run. */
function approvalNote(step: Step): string {
  if (!step.settled?.approved) return step.settled?.by === 'timeout' ? 'no answer' : ''
  return step.settled.by === 'auto_run' ? 'auto-run' : 'approved'
}

function ToolSteps({ run, onDecide }: { run: Run; onDecide: (callId: string, approve: boolean) => void }) {
  const all = steps(run)
  if (all.length === 0) return null
  const live = run.state === 'sending' || run.state === 'streaming'
  return (
    <ul className="mt-3 space-y-2">
      {all.map((step) => {
        const { command, text } = describeCall(step.call)
        const outcome = step.result?.outcome ?? 'ok'
        const refused = outcome === 'blocked' || outcome === 'denied'
        const waiting = live && !!step.asked && !step.settled && !step.result
        const output = body(step)
        const note = approvalNote(step)
        const details = step.call.input.cwd ?? step.call.input.explanation
        return (
          <li
            key={step.call.callId}
            className={cx('rounded-md px-3 py-2', refused || waiting ? 'bg-warning-tint' : 'bg-surface-secondary')}
          >
            <div className="flex items-start gap-2 text-caption font-medium text-secondary">
              <Icon
                name={refused || waiting ? 'warning' : 'wrench'}
                size={13}
                className={cx('mt-0.5 shrink-0', (refused || waiting) && 'text-warning')}
              />
              {command ? (
                <code className="min-w-0 flex-1 whitespace-pre-wrap break-all font-mono text-caption text-primary">{text}</code>
              ) : (
                <span className="min-w-0 flex-1">
                  {actor(run)} called {text}
                  <span className="mt-0.5 block break-all font-mono text-caption2 font-normal">{JSON.stringify(step.call.input)}</span>
                </span>
              )}
              {!step.result && live && !waiting && <StatusDot kind="muted" pulse className="mt-1" />}
              {note && <span className="shrink-0 text-caption2 font-normal text-tertiary">{note}</span>}
              {step.result && OUTCOME_LABEL[outcome] && (
                <span
                  className={cx(
                    'shrink-0 rounded-full px-2 py-0.5 text-caption2',
                    refused ? 'bg-surface text-warning' : 'bg-critical-tint text-critical',
                  )}
                >
                  {OUTCOME_LABEL[outcome]}
                </span>
              )}
            </div>
            {command && typeof details === 'string' && details && (
              <div className="mt-1 pl-[21px] text-caption2 text-tertiary">{details}</div>
            )}
            {waiting && (
              <div className="mt-2 flex flex-wrap items-center gap-2 pl-[21px]">
                <span className="mr-auto text-caption text-primary">
                  {step.asked?.reason ?? 'This needs your approval'}.
                  {step.asked?.level === 'always_ask' && run.request.autoRun ? ' Auto-run does not cover it.' : ''} Run it?
                </span>
                <Button size="sm" variant="secondary" className="bg-surface" onClick={() => onDecide(step.call.callId, false)}>
                  Deny
                </Button>
                <Button size="sm" variant="primary" onClick={() => onDecide(step.call.callId, true)}>
                  Approve
                </Button>
              </div>
            )}
            {step.result && (
              <pre
                className={cx(
                  'mt-1.5 max-h-64 overflow-auto font-mono text-caption2',
                  // command output is columns: scroll sideways rather than wrap them apart
                  command && !refused ? 'whitespace-pre' : 'whitespace-pre-wrap break-words',
                  refused ? 'text-primary' : 'text-secondary',
                )}
              >
                {outcome === 'denied'
                  ? step.settled?.by === 'timeout'
                    ? 'Not run: nobody answered the approval request in time.'
                    : 'Not run: you denied it.'
                  : outcome === 'blocked'
                    ? output.replace(/^BLOCKED:\s*/, '')
                    : output || '(no output)'}
              </pre>
            )}
          </li>
        )
      })}
    </ul>
  )
}

function Parsed({ run }: { run: Run }) {
  const parsed = find(run, 'parsed')
  const parseError = find(run, 'parse_error')
  if (parsed) {
    return (
      <div className="mt-3 rounded-md border border-stroke-light p-3">
        <div className="text-caption font-medium text-secondary">Parsed answer</div>
        <p className="mt-1 text-sm text-primary">{parsed.diagnosis}</p>
        <div className="mt-2 flex items-center gap-3">
          <div className="h-1.5 flex-1 overflow-hidden rounded-full bg-surface-secondary" role="img" aria-label={`Confidence ${parsed.confidence} out of 100`}>
            <div className="h-full rounded-full bg-accent" style={{ width: `${parsed.confidence}%` }} />
          </div>
          <span className="text-caption tabular-nums text-secondary">Confidence {parsed.confidence} / 100</span>
        </div>
      </div>
    )
  }
  if (parseError) {
    return (
      <p className="mt-3 flex items-start gap-2 rounded-md bg-warning-tint p-3 text-caption text-primary">
        <Icon name="warning" size={14} className="mt-px shrink-0 text-warning" />
        The reply did not match the JSON contract. {parseError.message}
      </p>
    )
  }
  return null
}

/** For an agent that keeps its conversations: a way back into this one, where the agent lives. */
function Continue({ run }: { run: Run }) {
  const session = find(run, 'done')?.session
  const guide = guideFor(run.agent)
  if (!session || !guide.continueUrl || run.testMode) return null
  return (
    <p className="mt-3 text-caption text-tertiary">
      <a href={guide.continueUrl(session)} className="inline-flex items-center gap-1 text-secondary underline underline-offset-2 hover:text-primary">
        {guide.continueLabel ?? 'Continue in VS Code'}
        <Icon name="arrow-right" size={12} />
      </a>{' '}
      with what was said here already in it.
    </p>
  )
}

/** One prompt and its reply: status, tool activity, the streamed text, then the parsed result. */
export function RunCard({ run, onDecide }: { run: Run; onDecide: (callId: string, approve: boolean) => void }) {
  const text = answerText(run)
  const error = find(run, 'error')
  const live = run.state === 'sending' || run.state === 'streaming'
  return (
    <article className="animate-fade-in rounded-lg border border-stroke-light bg-surface p-5 shadow-card">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <StatusLine run={run} />
        <div className="flex items-center gap-2 text-caption2 text-tertiary">
          <span>{run.agent.label}</span>
          {run.testMode && <span className="rounded-full bg-warning-tint px-2 py-0.5 font-medium text-warning">test mode</span>}
          {run.request.structured && <span>JSON</span>}
          {run.request.toolset && <span>{run.request.tools ? `${run.request.tools.length} tools` : `${run.request.toolset} tools`}</span>}
          {run.request.autoRun && <span className="rounded-full bg-warning-tint px-2 py-0.5 font-medium text-warning">auto-run</span>}
        </div>
      </div>

      <p className="mt-3 border-l-2 border-stroke pl-3 text-sm text-secondary">{run.request.prompt}</p>

      <ToolSteps run={run} onDecide={onDecide} />

      {(text || live) && (
        <div
          aria-live="polite"
          className={cx(
            'mt-3 text-sm text-primary',
            run.request.structured && 'whitespace-pre-wrap break-words rounded-md bg-surface-secondary p-3 font-mono text-footnote',
          )}
        >
          {run.request.structured ? text : <Markdown text={text} />}
          {live && <span className="ml-0.5 inline-block h-4 w-1.5 translate-y-0.5 animate-pulse-subtle rounded-sm bg-accent" />}
        </div>
      )}

      <Parsed run={run} />

      <Continue run={run} />

      {error && error.code !== 'cancelled' && (
        <p className="mt-3 flex items-start gap-2 rounded-md bg-critical-tint p-3 text-caption text-primary">
          <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
          <span>
            {error.message} <span className="font-mono text-tertiary">({error.code})</span>
          </span>
        </p>
      )}
    </article>
  )
}
