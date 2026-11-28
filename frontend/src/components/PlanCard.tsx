import { cx } from '../lib/cx'
import type { Plan, PlanStep } from '../types/triage'
import { Spinner } from './prompt/parts'
import { Icon } from './ui/Icons'

const SAID: Record<PlanStep['status'], string> = {
  done: 'Done',
  in_progress: 'In progress',
  pending: 'Not started',
  skipped: 'Skipped',
}

/** The mark in front of a step. A step in progress only spins while the agent is still at work. */
function Mark({ status, live }: { status: PlanStep['status']; live: boolean }) {
  if (status === 'done') return <Icon name="check" size={13} className="text-healthy" />
  if (status === 'in_progress' && live) return <Spinner size={12} />
  if (status === 'skipped') return <span className="h-px w-2.5 bg-current text-tertiary" />
  return <Icon name="ring" size={12} className={status === 'in_progress' ? 'text-accent' : 'text-tertiary'} />
}

/**
 * The agent's plan as a checklist. There is one for an answer: it stays where the agent first
 * showed it, and its steps tick off as the work goes on.
 *
 * @param live the agent is still answering
 */
export function PlanCard({ plan, live }: { plan: Plan; live: boolean }) {
  const settled = plan.steps.filter((step) => step.status === 'done' || step.status === 'skipped').length
  return (
    <section aria-label="Plan" className="rounded-lg border border-stroke-light px-4 py-3">
      <h3 className="flex items-baseline gap-2 text-caption font-semibold text-secondary">
        Plan
        <span className="font-normal tabular-nums text-tertiary">
          {settled} of {plan.steps.length}
        </span>
      </h3>
      <ol className="mt-2 space-y-1.5">
        {plan.steps.map((step, index) => (
          <li key={`${index}:${step.text}`} className="flex items-start gap-2.5 text-footnote">
            <span className="mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center" role="img" aria-label={SAID[step.status]}>
              <Mark status={step.status} live={live} />
            </span>
            <span
              className={cx(
                'min-w-0 break-words',
                step.status === 'in_progress' ? 'font-medium text-primary' : step.status === 'done' ? 'text-secondary' : 'text-tertiary',
                step.status === 'skipped' && 'line-through',
              )}
            >
              {step.text}
            </span>
          </li>
        ))}
      </ol>
    </section>
  )
}
