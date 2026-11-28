import { answerText } from '../hooks/usePromptRuns'
import type { PromptEvent, Run } from '../types/triage'
import { cx } from '../lib/cx'
import { Markdown } from './Markdown'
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
  return (
    <span className="flex items-center gap-1.5 text-caption text-secondary">
      <StatusDot kind="muted" pulse /> {run.state === 'sending' ? 'Sending to VS Code' : 'Copilot is answering'}
    </span>
  )
}

interface Step {
  call: Of<'tool_call'>
  result?: Of<'tool_result'>
}

/** Each tool call with the result that answers it. A call without a result is still running. */
function steps(run: Run): Step[] {
  const results = new Map<string, Of<'tool_result'>>()
  for (const event of run.events) if (event.type === 'tool_result') results.set(event.callId, event)
  return run.events
    .filter((event): event is Of<'tool_call'> => event.type === 'tool_call')
    .map((call) => ({ call, result: results.get(call.callId) }))
}

/** `oc get pods -n demo` for the oc tool; the tool name for anything else. */
function describeCall(call: Of<'tool_call'>): { command: boolean; text: string } {
  const args = call.input.args ?? call.input.command
  if (call.name === 'run_oc' && (Array.isArray(args) || typeof args === 'string')) {
    const words = Array.isArray(args) ? args.map(String) : [args]
    const line = words.map((word) => (/[\s'"]/.test(word) && Array.isArray(args) ? `'${word}'` : word)).join(' ')
    return { command: true, text: /^(oc|kubectl)\b/.test(line) ? line : `oc ${line}` }
  }
  return { command: false, text: call.name }
}

/** The oc tool repeats the command on the first line of its output; the header already shows it. */
function body(step: Step): string {
  const output = (step.result?.output ?? '').trim()
  return step.call.name === 'run_oc' ? output.replace(/^\$ .*\n?/, '').trim() : output
}

const OUTCOME_LABEL = { ok: '', failed: 'failed', blocked: 'blocked' } as const

function ToolSteps({ run }: { run: Run }) {
  const all = steps(run)
  if (all.length === 0) return null
  const live = run.state === 'sending' || run.state === 'streaming'
  const actor = run.testMode ? 'The fake model' : 'Copilot'
  return (
    <ul className="mt-3 space-y-2">
      {all.map((step) => {
        const { command, text } = describeCall(step.call)
        const outcome = step.result?.outcome ?? 'ok'
        const blocked = outcome === 'blocked'
        const output = body(step)
        return (
          <li
            key={step.call.callId}
            className={cx('rounded-md px-3 py-2', blocked ? 'bg-warning-tint' : 'bg-surface-secondary')}
          >
            <div className="flex items-start gap-2 text-caption font-medium text-secondary">
              <Icon name={blocked ? 'warning' : 'wrench'} size={13} className={cx('mt-0.5 shrink-0', blocked && 'text-warning')} />
              {command ? (
                <code className="min-w-0 flex-1 break-all font-mono text-caption text-primary">{text}</code>
              ) : (
                <span className="min-w-0 flex-1">
                  {actor} called {text}
                  <span className="mt-0.5 block break-all font-mono text-caption2 font-normal">{JSON.stringify(step.call.input)}</span>
                </span>
              )}
              {!step.result && live && <StatusDot kind="muted" pulse className="mt-1" />}
              {step.result && OUTCOME_LABEL[outcome] && (
                <span
                  className={cx(
                    'shrink-0 rounded-full px-2 py-0.5 text-caption2',
                    blocked ? 'bg-surface text-warning' : 'bg-critical-tint text-critical',
                  )}
                >
                  {OUTCOME_LABEL[outcome]}
                </span>
              )}
            </div>
            {step.result && (
              <pre
                className={cx(
                  'mt-1.5 max-h-64 overflow-auto font-mono text-caption2',
                  // command output is columns: scroll sideways rather than wrap them apart
                  command && !blocked ? 'whitespace-pre' : 'whitespace-pre-wrap break-words',
                  blocked ? 'text-primary' : 'text-secondary',
                )}
              >
                {blocked ? output.replace(/^BLOCKED:\s*/, '') : output || '(no output)'}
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

/** One prompt and its reply: status, tool activity, the streamed text, then the parsed result. */
export function RunCard({ run }: { run: Run }) {
  const text = answerText(run)
  const error = find(run, 'error')
  const live = run.state === 'sending' || run.state === 'streaming'
  return (
    <article className="animate-fade-in rounded-lg border border-stroke-light bg-surface p-5 shadow-card">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <StatusLine run={run} />
        <div className="flex items-center gap-2 text-caption2 text-tertiary">
          {run.testMode && <span className="rounded-full bg-warning-tint px-2 py-0.5 font-medium text-warning">test mode</span>}
          {run.request.structured && <span>JSON</span>}
          {run.request.toolset && <span>{run.request.toolset} tools</span>}
        </div>
      </div>

      <p className="mt-3 border-l-2 border-stroke pl-3 text-sm text-secondary">{run.request.prompt}</p>

      <ToolSteps run={run} />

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
