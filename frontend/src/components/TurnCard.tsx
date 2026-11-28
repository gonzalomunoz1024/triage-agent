import { guideFor } from '../lib/agents'
import { cx } from '../lib/cx'
import { answerText, find, isLive, pendingApprovals, pendingQuestions, timeline } from '../lib/runs'
import type { Run } from '../types/triage'
import { FindingsCard } from './FindingsCard'
import { Markdown } from './Markdown'
import { QuestionCard } from './QuestionCard'
import { ToolStep } from './ToolStep'
import { Icon } from './ui/Icons'
import { StatusDot } from './ui/StatusDot'

/** Who is on the other end, as the page names it. */
function actor(run: Run): string {
  return run.testMode ? `The fake ${run.agent.label}` : run.agent.label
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
  if (pendingQuestions(run).length > 0) {
    return (
      <span className="flex items-center gap-1.5 text-caption font-medium text-accent">
        <StatusDot kind="warning" pulse /> Waiting for your answer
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
      <StatusDot kind="muted" pulse /> {run.state === 'sending' ? 'Sending to VS Code' : `${actor(run)} is working`}
    </span>
  )
}

function Parsed({ run }: { run: Run }) {
  const parsed = find(run, 'parsed')
  const parseError = find(run, 'parse_error')
  if (parsed) {
    return (
      <div className="rounded-md border border-stroke-light p-3">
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
      <p className="flex items-start gap-2 rounded-md bg-warning-tint p-3 text-caption text-primary">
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
    <p className="text-caption text-tertiary">
      <a href={guide.continueUrl(session)} className="inline-flex items-center gap-1 text-secondary underline underline-offset-2 hover:text-primary">
        {guide.continueLabel ?? 'Continue in VS Code'}
        <Icon name="arrow-right" size={12} />
      </a>{' '}
      with what was said here already in it.
    </p>
  )
}

const NUDGE_NOTE = {
  stopped_early: 'The model stopped before it had an answer, so the app told it to carry on.',
  no_report: 'The model stalled again, so the app told it to finish with a report.',
} as const

interface Props {
  run: Run
  /** the name of each skill by its id, for the skills a message carries */
  skillNames?: Record<string, string>
  onDecide: (callId: string, approve: boolean) => void
  onAnswer: (callId: string, text: string) => void
}

/**
 * One exchange of a session: what the person said, then everything that came back for it in the
 * order it happened: the model's words, its tool calls, its questions and its report.
 */
export function TurnCard({ run, skillNames, onDecide, onAnswer }: Props) {
  const live = isLive(run)
  const items = timeline(run)
  const error = find(run, 'error')
  const waitingOn = new Set(pendingQuestions(run))
  // a model that is only waiting for the person is not typing
  const typing = live && waitingOn.size === 0 && pendingApprovals(run).length === 0
  const nothingYet = items.length === 0 && !answerText(run)
  return (
    <article className="animate-fade-in space-y-3">
      <div className="flex flex-col items-end gap-1.5">
        <p className="max-w-[85%] whitespace-pre-wrap break-words rounded-xl rounded-br-sm bg-accent px-4 py-2.5 text-sm text-white shadow-sm">{run.request.prompt}</p>
        {run.request.skills && run.request.skills.length > 0 && (
          <p className="flex max-w-[85%] flex-wrap justify-end gap-1.5" aria-label="Skills attached to this message">
            {run.request.skills.map((skill) => (
              <span key={skill} className="inline-flex items-center gap-1 rounded-full bg-accent-tint px-2 py-0.5 text-caption2 font-medium text-accent">
                <Icon name="spark" size={10} />
                {skillNames?.[skill] ?? skill}
              </span>
            ))}
          </p>
        )}
      </div>

      <div className="rounded-lg border border-stroke-light bg-surface p-5 shadow-card">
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

        <div className="mt-3 space-y-3" aria-live="polite">
          {items.map((item, index) => {
            const last = index === items.length - 1
            switch (item.kind) {
              case 'text':
                return (
                  <div
                    key={item.key}
                    className={cx(
                      'text-sm text-primary',
                      run.request.structured && 'whitespace-pre-wrap break-words rounded-md bg-surface-secondary p-3 font-mono text-footnote',
                    )}
                  >
                    {run.request.structured ? item.text : <Markdown text={item.text} />}
                    {typing && last && <span className="ml-0.5 inline-block h-4 w-1.5 translate-y-0.5 animate-pulse-subtle rounded-sm bg-accent" />}
                  </div>
                )
              case 'step':
                return <ToolStep key={item.key} step={item.step} actor={actor(run)} live={live} autoRun={!!run.request.autoRun} onDecide={onDecide} />
              case 'question':
                return (
                  <QuestionCard
                    key={item.key}
                    question={item.question}
                    answered={item.answered}
                    waiting={waitingOn.has(item.question.callId)}
                    onAnswer={(text) => onAnswer(item.question.callId, text)}
                  />
                )
              case 'findings':
                return <FindingsCard key={item.key} findings={item.findings} />
              case 'nudge':
                return (
                  <p key={item.key} className="flex items-center gap-2 text-caption2 text-tertiary">
                    <span className="h-px flex-1 bg-stroke-light" />
                    {NUDGE_NOTE[item.reason] ?? NUDGE_NOTE.stopped_early}
                    <span className="h-px flex-1 bg-stroke-light" />
                  </p>
                )
            }
          })}
          {typing && (nothingYet || items[items.length - 1]?.kind !== 'text') && (
            <span className="inline-block h-4 w-1.5 animate-pulse-subtle rounded-sm bg-accent" aria-label="Working" />
          )}

          <Parsed run={run} />
          <Continue run={run} />

          {error && error.code !== 'cancelled' && (
            <p className="flex items-start gap-2 rounded-md bg-critical-tint p-3 text-caption text-primary">
              <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
              <span>
                {error.message} <span className="font-mono text-tertiary">({error.code})</span>
              </span>
            </p>
          )}
        </div>
      </div>
    </article>
  )
}
