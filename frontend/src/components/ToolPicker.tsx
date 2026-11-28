import type { ToolChoice } from '../types/triage'
import { cx } from '../lib/cx'

interface Props {
  choices: ToolChoice[]
  /** names the person switched off; everything else is on */
  off: string[]
  onChange: (off: string[]) => void
  /** the most tools one prompt can carry */
  max: number
}

const GROUPS: Array<{ source: ToolChoice['source']; title: string }> = [
  { source: 'app', title: 'Triage Agent' },
  { source: 'bridge', title: 'This Mac' },
  { source: 'vscode', title: 'VS Code' },
]

/**
 * Every tool the model can be given, each with a switch. Nothing has to be chosen: all of them
 * are on unless the person turns one off here.
 */
export function ToolPicker({ choices, off, onChange, max }: Props) {
  const isOff = (name: string) => off.includes(name)
  const on = choices.filter((choice) => !isOff(choice.name))
  const toggle = (name: string) => onChange(isOff(name) ? off.filter((item) => item !== name) : [...off, name])
  const link = 'text-tertiary underline-offset-2 hover:text-primary hover:underline disabled:opacity-50 disabled:hover:no-underline'
  return (
    <div className="mt-3 rounded-md border border-stroke-light">
      <div className="flex items-center justify-between gap-3 border-b border-stroke-light px-3 py-2 text-caption text-secondary">
        <span>
          {on.length} of {choices.length} tools on
          {on.length > max && <span className="text-warning"> · only the first {max} fit in one prompt</span>}
        </span>
        <span className="flex gap-3">
          <button onClick={() => onChange([])} disabled={off.length === 0} className={link}>
            All on
          </button>
          <button onClick={() => onChange(choices.map((choice) => choice.name))} disabled={on.length === 0} className={link}>
            All off
          </button>
        </span>
      </div>
      <div className="max-h-80 overflow-y-auto">
        {GROUPS.map((group) => {
          const tools = choices.filter((choice) => choice.source === group.source)
          if (tools.length === 0) return null
          return (
            <section key={group.source}>
              <h3 className="bg-surface-secondary px-3 py-1 text-caption2 font-semibold uppercase tracking-wide text-tertiary">
                {group.title}
              </h3>
              <ul className="divide-y divide-stroke-light">
                {tools.map((choice) => (
                  <li key={choice.name}>
                    <label className="flex cursor-pointer items-start gap-2.5 px-3 py-2 hover:bg-surface-secondary">
                      <input
                        type="checkbox"
                        checked={!isOff(choice.name)}
                        onChange={() => toggle(choice.name)}
                        className="mt-0.5 h-3.5 w-3.5 shrink-0 accent-(--color-neutral)"
                      />
                      <span className="min-w-0 flex-1">
                        <span className="flex flex-wrap items-center gap-x-2 gap-y-0.5">
                          <code className="break-all font-mono text-caption text-primary">{choice.name}</code>
                          <span className={cx('text-caption2', choice.approval === 'none' ? 'text-tertiary' : 'text-warning')}>
                            {choice.approval === 'none' ? 'runs without asking' : 'asks first'}
                          </span>
                        </span>
                        {choice.description && <span className="mt-0.5 block text-caption2 text-tertiary">{choice.description}</span>}
                      </span>
                    </label>
                  </li>
                ))}
              </ul>
            </section>
          )
        })}
      </div>
    </div>
  )
}
