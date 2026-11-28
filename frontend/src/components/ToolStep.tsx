import { cx } from '../lib/cx'
import type { Of, Step } from '../lib/runs'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'
import { StatusDot } from './ui/StatusDot'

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

interface Props {
  step: Step
  /** who called it, as the page names them */
  actor: string
  /** the run it belongs to is still going */
  live: boolean
  /** the run was sent with auto-run on */
  autoRun: boolean
  onDecide: (callId: string, approve: boolean) => void
}

/** One tool call: what was asked for, whether it waits for the person, and what came back. */
export function ToolStep({ step, actor, live, autoRun, onDecide }: Props) {
  const { command, text } = describeCall(step.call)
  const outcome = step.result?.outcome ?? 'ok'
  const refused = outcome === 'blocked' || outcome === 'denied'
  const waiting = live && !!step.asked && !step.settled && !step.result
  const output = body(step)
  const note = approvalNote(step)
  const details = step.call.input.cwd ?? step.call.input.explanation
  return (
    <div className={cx('rounded-md px-3 py-2', refused || waiting ? 'bg-warning-tint' : 'bg-surface-secondary')}>
      <div className="flex items-start gap-2 text-caption font-medium text-secondary">
        <Icon name={refused || waiting ? 'warning' : 'wrench'} size={13} className={cx('mt-0.5 shrink-0', (refused || waiting) && 'text-warning')} />
        {command ? (
          <code className="min-w-0 flex-1 whitespace-pre-wrap break-all font-mono text-caption text-primary">{text}</code>
        ) : (
          <span className="min-w-0 flex-1">
            {actor} called {text}
            <span className="mt-0.5 block break-all font-mono text-caption2 font-normal">{JSON.stringify(step.call.input)}</span>
          </span>
        )}
        {!step.result && live && !waiting && <StatusDot kind="muted" pulse className="mt-1" />}
        {note && <span className="shrink-0 text-caption2 font-normal text-tertiary">{note}</span>}
        {step.result && OUTCOME_LABEL[outcome] && (
          <span className={cx('shrink-0 rounded-full px-2 py-0.5 text-caption2', refused ? 'bg-surface text-warning' : 'bg-critical-tint text-critical')}>
            {OUTCOME_LABEL[outcome]}
          </span>
        )}
      </div>
      {command && typeof details === 'string' && details && <div className="mt-1 pl-[21px] text-caption2 text-tertiary">{details}</div>}
      {waiting && (
        <div className="mt-2 flex flex-wrap items-center gap-2 pl-[21px]">
          <span className="mr-auto text-caption text-primary">
            {step.asked?.reason ?? 'This needs your approval'}.
            {step.asked?.level === 'always_ask' && autoRun ? ' Auto-run does not cover it.' : ''} Run it?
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
    </div>
  )
}
