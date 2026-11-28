import { cx } from '../../lib/cx'
import type { ModelInfo } from '../../types/triage'
import type { AgentOption } from '../../hooks/useAgent'
import { Icon } from '../ui/Icons'
import { StatusDot } from '../ui/StatusDot'

interface Props {
  options: AgentOption[]
  agent: string | undefined
  onAgent: (id: string) => void
  /** the chosen agent's models; empty when it picks its own */
  models: ModelInfo[]
  /** '' for automatic */
  model: string
  onModel: (id: string) => void
  /** leave the models out: for a place that only chooses who answers */
  agentsOnly?: boolean
}

function Row({ on, onClick, children, hint }: { on: boolean; onClick: () => void; children: React.ReactNode; hint?: string }) {
  return (
    <li>
      <button
        type="button"
        role="menuitemradio"
        aria-checked={on}
        onClick={onClick}
        title={hint}
        className="flex w-full items-center gap-2.5 rounded-md px-2 py-1.5 text-left transition-colors hover:bg-surface-secondary"
      >
        <Icon name="check" size={14} strokeWidth={2.4} className={cx('shrink-0', on ? 'text-accent' : 'text-transparent')} />
        <span className="flex min-w-0 flex-1 items-center gap-2 text-sm text-primary">{children}</span>
      </button>
    </li>
  )
}

/** Who answers, and with which model. */
export function AgentMenu({ options, agent, onAgent, models, model, onModel, agentsOnly }: Props) {
  return (
    <div>
      {(options.length > 1 || agentsOnly) && (
        <>
          <div className="px-3.5 pt-3 text-caption font-semibold uppercase tracking-wide text-tertiary">Agent</div>
          <ul className="p-1.5" aria-label="Agent">
            {options.map((option) => (
              <Row key={option.id} on={option.id === agent} onClick={() => onAgent(option.id)} hint={option.hint}>
                <span className="truncate font-medium">{option.label}</span>
                {option.available !== undefined && <StatusDot kind={option.available ? 'ok' : 'muted'} className="h-1.5 w-1.5" />}
                {option.id !== agent && (option.waiting ?? 0) > 0 && <Waiting count={option.waiting ?? 0} />}
                <span className="ml-auto truncate pl-2 text-caption2 text-tertiary">{option.available === false ? 'Not ready' : option.hint}</span>
              </Row>
            ))}
          </ul>
        </>
      )}
      {!agentsOnly && (
        <>
          <div className={cx('px-3.5 pt-3 text-caption font-semibold uppercase tracking-wide text-tertiary', options.length > 1 && 'border-t border-stroke-light')}>
            Model
          </div>
          <ul className="max-h-64 overflow-y-auto p-1.5" aria-label="Model">
            <Row on={model === ''} onClick={() => onModel('')}>
              <span className="font-medium">Automatic</span>
              <span className="ml-auto pl-2 text-caption2 text-tertiary">the agent's own pick</span>
            </Row>
            {models.map((candidate) => (
              <Row key={candidate.id} on={candidate.id === model} onClick={() => onModel(candidate.id)}>
                <span className="truncate">{candidate.name}</span>
              </Row>
            ))}
          </ul>
        </>
      )}
    </div>
  )
}

/** How many things wait on the person under an agent that is not the one on screen. */
export function Waiting({ count }: { count: number }) {
  return (
    <span
      className="inline-flex min-w-4 shrink-0 items-center justify-center rounded-full bg-warning px-1 text-caption2 font-semibold text-white"
      aria-label={`${count} waiting for you`}
    >
      {count}
    </span>
  )
}
