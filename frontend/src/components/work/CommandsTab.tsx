import { cx } from '../../lib/cx'
import { OUTCOME_LABEL, shownOutput } from '../../lib/steps'
import type { CommandEntry, StepState } from '../../lib/work'
import { Lines } from '../Lines'
import { CopyButton } from '../ui/CopyButton'
import { StatusDot, type DotKind } from '../ui/StatusDot'
import { Empty } from './parts'

const DOT: Record<StepState, { kind: DotKind; pulse?: boolean; said: string }> = {
  running: { kind: 'muted', pulse: true, said: 'Running' },
  waiting: { kind: 'warning', pulse: true, said: 'Waiting for your approval' },
  stopped: { kind: 'muted', said: 'Stopped' },
  ok: { kind: 'ok', said: 'Ran' },
  failed: { kind: 'error', said: 'Failed' },
  blocked: { kind: 'warning', said: 'Blocked' },
  denied: { kind: 'warning', said: 'Denied' },
}

/** What stands in for the output of a command that has none yet. */
const PENDING: Partial<Record<StepState, string>> = {
  running: 'Running…',
  waiting: 'It waits for your approval in the chat.',
  stopped: 'It was stopped before it finished.',
}

function Command({ entry }: { entry: CommandEntry }) {
  const dot = DOT[entry.state]
  const refused = entry.state === 'blocked' || entry.state === 'denied'
  const label = entry.step.result ? OUTCOME_LABEL[entry.step.result.outcome ?? 'ok'] : ''
  return (
    <li data-command="" data-state={entry.state} className="min-w-0">
      <div className="flex items-start gap-2">
        {/* the dot sits on the first line of the command, however many lines it wraps to */}
        <StatusDot kind={dot.kind} pulse={dot.pulse} className="mt-[6.5px] h-1.5 w-1.5" />
        <span className="sr-only">{dot.said}:</span>
        <code className="min-w-0 flex-1 whitespace-pre-wrap break-words font-mono text-code font-medium text-primary">{entry.text}</code>
        {label && (
          <span className={cx('shrink-0 rounded-full px-2 py-0.5 text-caption', refused ? 'bg-warning-tint text-warning' : 'bg-critical-tint text-critical')}>
            {label}
          </span>
        )}
        <CopyButton text={entry.text} label="Copy the command" className="-mt-0.5" />
      </div>
      <div className="min-w-0 pl-3.5">
        {entry.details && <div className="break-words text-caption text-tertiary">{entry.details}</div>}
        {entry.step.result ? (
          <Lines
            // what a command printed is columns: it scrolls sideways rather than wrap apart
            columns={!refused}
            ends="both"
            className={refused ? 'text-primary' : 'text-primary/75'}
            text={shownOutput(entry.step)}
          />
        ) : (
          <p className="mt-1 text-caption text-tertiary">{PENDING[entry.state]}</p>
        )}
      </div>
    </li>
  )
}

/** Every command the agent ran in the session, oldest first, the way a terminal keeps them. */
export function CommandsTab({ commands }: { commands: CommandEntry[] }) {
  if (commands.length === 0) return <Empty icon="terminal">No command has been run in this session yet.</Empty>
  return (
    <ol aria-label="Commands of this session" className="space-y-5">
      {commands.map((entry) => (
        <Command key={entry.key} entry={entry} />
      ))}
    </ol>
  )
}
