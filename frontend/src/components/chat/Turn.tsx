import { ErrorBoundary } from '../ErrorBoundary'
import { guideFor } from '../../lib/agents'
import { cx } from '../../lib/cx'
import { blocks, find, isLive, pendingApprovals, pendingQuestions, took, type Block } from '../../lib/runs'
import type { Run } from '../../types/triage'
import { FindingsCard } from '../FindingsCard'
import { Markdown } from '../Markdown'
import { PlanCard } from '../PlanCard'
import { QuestionCard } from '../QuestionCard'
import { ToolStep } from '../ToolStep'
import { Icon } from '../ui/Icons'
import { Bubble } from './Bubble'
import { Pictures } from './Pictures'
import { Work } from './Work'

/** Who is on the other end, as the page names it. */
function actor(run: Run): string {
  return run.testMode ? `The fake ${run.agent.label}` : run.agent.label
}

/** The quiet line under a reply: who answered, with what, and how long it took. */
function Footer({ run }: { run: Run }) {
  const done = find(run, 'done')
  const error = find(run, 'error')
  const parts: string[] = []
  if (done) parts.push(`Answered by ${done.model}${done.durationMs == null ? '' : ` in ${(done.durationMs / 1000).toFixed(1)} s`}`)
  else if (error) parts.push(error.code === 'cancelled' ? 'Stopped' : 'Failed')
  else if (pendingQuestions(run).length > 0) parts.push('Waiting for your answer')
  else if (pendingApprovals(run).length > 0) parts.push('Waiting for your approval')
  else parts.push(run.state === 'sending' ? 'Sending to VS Code' : `${actor(run)} is working`)
  parts.push(run.agent.label)
  if (run.request.structured) parts.push('JSON')
  return (
    <p className="flex flex-wrap items-center gap-x-1.5 gap-y-1 text-caption text-tertiary">
      <span className={cx(error && error.code !== 'cancelled' && 'text-critical')}>{parts[0]}</span>
      {parts.slice(1).map((part) => (
        <span key={part}>· {part}</span>
      ))}
      {run.testMode && <span className="rounded-full bg-warning-tint px-2 py-0.5 font-medium text-warning">test mode</span>}
      {run.request.autoRun && <span className="rounded-full bg-warning-tint px-2 py-0.5 font-medium text-warning">auto-run</span>}
    </p>
  )
}

function Parsed({ run }: { run: Run }) {
  const parsed = find(run, 'parsed')
  const parseError = find(run, 'parse_error')
  if (parsed) {
    return (
      <div className="rounded-md border border-stroke-light p-3">
        <div className="text-caption font-medium text-secondary">Parsed answer</div>
        <p className="mt-1 text-prose text-primary">{parsed.diagnosis}</p>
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

/** What one stretch of work was, in a few words: the command of its last call, or how many calls. */
function workDetail(block: Extract<Block, { kind: 'work' }>): string {
  const steps = block.items.filter((item) => item.kind === 'step')
  if (steps.length === 0) return ''
  return `${steps.length} step${steps.length === 1 ? '' : 's'}`
}

interface Props {
  run: Run
  /** the name of each skill by its id, for the skills a message carries */
  skillNames?: Record<string, string>
  onDecide: (callId: string, approve: boolean) => void
  onAnswer: (callId: string, text: string) => void
}

/**
 * One exchange of a session, as a chat shows it: what the person said on the right, then what came
 * back, in the order it happened. The model's words are plain text; its tool calls fold into one
 * line per stretch of work; its questions and its report are cards.
 */
export function Turn({ run, skillNames, onDecide, onAnswer }: Props) {
  const live = isLive(run)
  const parts = blocks(run)
  const error = find(run, 'error')
  const waitingOn = new Set(pendingQuestions(run))
  // a model that is only waiting for the person is not typing
  const typing = live && waitingOn.size === 0 && pendingApprovals(run).length === 0
  const lastPart = parts[parts.length - 1]
  return (
    <article className="animate-fade-in space-y-5">
      <Bubble
        text={run.request.prompt}
        below={
          <>
            {run.images && run.images.length > 0 && <Pictures images={run.images} sending={run.state === 'sending'} />}
            {run.request.skills && run.request.skills.length > 0 && (
              <p className="flex max-w-[85%] flex-wrap justify-end gap-1.5" aria-label="Skills attached to this message">
                {run.request.skills.map((skill) => (
                  <span key={skill} className="inline-flex items-center gap-1 rounded-full bg-accent-tint px-2 py-0.5 text-caption font-medium text-accent">
                    <Icon name="spark" size={10} />
                    {skillNames?.[skill] ?? skill}
                  </span>
                ))}
              </p>
            )}
          </>
        }
      />

      <div className="space-y-3.5" aria-live="polite">
        {parts.map((part, index) => {
          const last = index === parts.length - 1
          switch (part.kind) {
            case 'text':
              return (
                <div
                  key={part.key}
                  className={cx(
                    'text-prose text-primary',
                    run.request.structured && 'whitespace-pre-wrap break-words rounded-md bg-surface-secondary p-3 font-mono text-code',
                  )}
                >
                  {run.request.structured ? (
                    part.text
                  ) : (
                    <ErrorBoundary what="This part of the answer">
                      <Markdown text={part.text} />
                    </ErrorBoundary>
                  )}
                  {typing && last && <span className="ml-0.5 inline-block h-4 w-1.5 translate-y-0.5 animate-pulse-subtle rounded-sm bg-accent" />}
                </div>
              )
            case 'work': {
              const going = live && part.last && !part.waiting
              return (
                <Work
                  key={part.key}
                  label={going ? 'Working' : part.ms === undefined ? 'Worked' : `Worked for ${took(part.ms)}`}
                  detail={workDetail(part)}
                  live={going}
                  attention={part.attention}
                  locked={part.waiting}
                >
                  {part.items.map((item) =>
                    item.kind === 'step' ? (
                      <ErrorBoundary key={item.key} what="This step">
                        <ToolStep step={item.step} actor={actor(run)} live={live} autoRun={!!run.request.autoRun} onDecide={onDecide} />
                      </ErrorBoundary>
                    ) : (
                      <p key={item.key} className="text-caption text-tertiary">
                        {NUDGE_NOTE[item.reason] ?? NUDGE_NOTE.stopped_early}
                      </p>
                    ),
                  )}
                </Work>
              )
            }
            case 'question':
              return (
                <ErrorBoundary key={part.key} what="This question">
                  <QuestionCard
                    question={part.question}
                    answered={part.answered}
                    waiting={waitingOn.has(part.question.callId)}
                    onAnswer={(text) => onAnswer(part.question.callId, text)}
                  />
                </ErrorBoundary>
              )
            case 'findings':
              return (
                <ErrorBoundary key={part.key} what="The findings">
                  <FindingsCard findings={part.findings} />
                </ErrorBoundary>
              )
            case 'plan':
              return (
                <ErrorBoundary key={part.key} what="The plan">
                  <PlanCard plan={part.plan} live={live} />
                </ErrorBoundary>
              )
          }
        })}
        {typing && lastPart?.kind !== 'text' && lastPart?.kind !== 'work' && (
          <span className="inline-block h-4 w-1.5 animate-pulse-subtle rounded-sm bg-accent" aria-label="Working" />
        )}

        <Parsed run={run} />
        <Continue run={run} />

        {error && error.code !== 'cancelled' && (
          <p className="flex items-start gap-2 rounded-md bg-critical-tint p-3 text-footnote text-primary">
            <Icon name="warning" size={14} className="mt-px shrink-0 text-critical" />
            <span>
              {error.message} <span className="font-mono text-tertiary">({error.code})</span>
            </span>
          </p>
        )}
        <Footer run={run} />
      </div>
    </article>
  )
}
