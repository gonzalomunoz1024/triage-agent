import { useState } from 'react'
import { cx } from '../lib/cx'
import type { Step } from '../lib/runs'
import { body, describeCall, FILE_VERBS, filesOf, linesRead, numberOf, OUTCOME_LABEL, preview, shownOutput } from '../lib/steps'
import { DiffLines, Lines } from './Lines'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'
import { StatusDot } from './ui/StatusDot'

/** What a tool was called with, for a tool the page has no better way to show. It is one long line: three of it are enough until asked. */
function Input({ input }: { input: Record<string, unknown> }) {
  const [all, setAll] = useState(false)
  const text = JSON.stringify(input)
  const long = text.length > 240
  return (
    <div className="mt-1 font-normal contain-inline-size">
      <div className={cx('break-all font-mono text-code text-secondary', long && !all && 'line-clamp-3')}>{text}</div>
      {long && (
        <button type="button" onClick={() => setAll(!all)} className="mt-0.5 text-caption font-medium text-secondary underline-offset-2 hover:text-primary hover:underline">
          {all ? 'Show less' : 'Show all of what it was called with'}
        </button>
      )}
    </div>
  )
}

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
  const verb = FILE_VERBS[step.call.name]
  const files = verb ? filesOf(step.call) : []
  const changes = verb && verb !== 'Read'
  const from = numberOf(step.call.input, ['start_line', 'startLine', 'offset', 'from'])
  const to = numberOf(step.call.input, ['end_line', 'endLine', 'to'])
  const read = linesRead(step)
  // what a change will do is shown until what it did comes back
  const planned = changes && !step.result ? preview(step.call) : ''
  return (
    <div className={cx('rounded-md px-3.5 py-2.5', refused || waiting ? 'bg-warning-tint' : 'bg-surface-secondary')} data-step={step.call.name}>
      <div className="flex items-start gap-2 text-footnote font-medium text-secondary">
        <Icon
          name={refused || waiting ? 'warning' : changes ? 'compose' : 'wrench'}
          size={14}
          className={cx('mt-0.5 shrink-0', (refused || waiting) && 'text-warning')}
        />
        {command ? (
          // a command wraps: however long it is, it does not ask for a wider step than its output needs
          <code className="min-w-0 flex-1 whitespace-pre-wrap break-words font-mono text-code font-medium text-primary contain-inline-size">{text}</code>
        ) : verb ? (
          <span className="min-w-0 flex-1">
            {verb}{' '}
            <code className="break-all font-mono text-code font-normal text-primary">{files.length > 0 ? files.join(', ') : 'a file'}</code>
            {verb === 'Read' && (read || from !== undefined) && (
              <span className="font-normal text-tertiary">
                {' '}
                {read ?? `from line ${from}${to !== undefined ? ` to ${to}` : ''}`}
              </span>
            )}
          </span>
        ) : (
          <div className="min-w-0 flex-1">
            {actor} called {text}
            <Input input={step.call.input} />
          </div>
        )}
        {!step.result && live && !waiting && <StatusDot kind="muted" pulse className="mt-1" />}
        {note && <span className="shrink-0 text-caption font-normal text-tertiary">{note}</span>}
        {step.result && OUTCOME_LABEL[outcome] && (
          <span className={cx('shrink-0 rounded-full px-2 py-0.5 text-caption', refused ? 'bg-surface text-warning' : 'bg-critical-tint text-critical')}>
            {OUTCOME_LABEL[outcome]}
          </span>
        )}
      </div>
      {command && typeof details === 'string' && details && <div className="mt-0.5 pl-[22px] text-caption text-tertiary">{details}</div>}
      {planned && <DiffLines text={planned} />}
      {waiting && (
        <div className="mt-2 flex flex-wrap items-center gap-2 pl-[22px]">
          <span className="mr-auto text-footnote text-primary">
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
      {step.result && changes && outcome === 'ok' && <DiffLines text={output} />}
      {step.result && !(changes && outcome === 'ok') && (
        <Lines
          // command output and the lines of a file are columns: they scroll sideways rather than wrap apart
          columns={(command && !refused) || (verb === 'Read' && outcome === 'ok')}
          ends={command ? 'both' : 'start'}
          className={refused ? 'text-primary' : 'text-primary/75'}
          text={shownOutput(step)}
        />
      )}
    </div>
  )
}
