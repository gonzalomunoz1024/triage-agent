import { answerText } from '../hooks/usePromptRuns'
import type { PromptEvent, Run } from '../types/triage'
import { cx } from '../lib/cx'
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

function ToolSteps({ run }: { run: Run }) {
  const steps = run.events.filter((event): event is Of<'tool_call'> | Of<'tool_result'> => event.type === 'tool_call' || event.type === 'tool_result')
  if (steps.length === 0) return null
  return (
    <ul className="mt-3 space-y-2">
      {steps.map((step, index) => (
        <li key={index} className="rounded-md bg-surface-secondary px-3 py-2">
          <div className="flex items-center gap-2 text-caption font-medium text-secondary">
            <Icon name="wrench" size={13} />
            {step.type === 'tool_call' ? `${run.testMode ? 'The fake model' : 'Copilot'} called ${step.name}` : `${step.name} returned`}
          </div>
          <pre className="mt-1 max-h-40 overflow-auto whitespace-pre-wrap break-words font-mono text-caption2 text-secondary">
            {step.type === 'tool_call' ? JSON.stringify(step.input) : step.output.trim()}
          </pre>
        </li>
      ))}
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
          {run.request.offerTools && <span>tools</span>}
        </div>
      </div>

      <p className="mt-3 border-l-2 border-stroke pl-3 text-sm text-secondary">{run.request.prompt}</p>

      <ToolSteps run={run} />

      {(text || live) && (
        <div
          aria-live="polite"
          className={cx(
            'mt-3 whitespace-pre-wrap break-words text-sm text-primary',
            run.request.structured && 'rounded-md bg-surface-secondary p-3 font-mono text-footnote',
          )}
        >
          {text}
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
