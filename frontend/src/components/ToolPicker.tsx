import type { ToolChoice } from '../types/triage'
import { cx } from '../lib/cx'

interface Props {
  choices: ToolChoice[]
  /** names switched on; null means the defaults */
  picked: string[] | null
  onPick: (next: string[] | null) => void
  max: number
}

export const isOn = (choice: ToolChoice, picked: string[] | null) => (picked ? picked.includes(choice.name) : choice.selected)

/** The tools VS Code offers, each with a switch. What is ticked is what the model may call. */
export function ToolPicker({ choices, picked, onPick, max }: Props) {
  const on = choices.filter((choice) => isOn(choice, picked))
  const toggle = (choice: ToolChoice) => {
    const names = new Set(on.map((item) => item.name))
    if (names.has(choice.name)) names.delete(choice.name)
    else names.add(choice.name)
    // keep the order VS Code listed them in
    onPick(choices.filter((item) => names.has(item.name)).map((item) => item.name))
  }
  return (
    <div className="mt-3 rounded-md border border-stroke-light">
      <div className="flex items-center justify-between gap-3 border-b border-stroke-light px-3 py-2 text-caption text-secondary">
        <span>
          {on.length} of {choices.length} tools offered to the model
          {on.length > max && <span className="text-critical"> · at most {max} can be sent</span>}
        </span>
        {picked && (
          <button onClick={() => onPick(null)} className="text-tertiary underline-offset-2 hover:text-primary hover:underline">
            Use the defaults
          </button>
        )}
      </div>
      <ul className="max-h-72 divide-y divide-stroke-light overflow-y-auto">
        {choices.map((choice) => (
          <li key={choice.name}>
            <label className="flex cursor-pointer items-start gap-2.5 px-3 py-2 hover:bg-surface-secondary">
              <input
                type="checkbox"
                checked={isOn(choice, picked)}
                onChange={() => toggle(choice)}
                className="mt-0.5 h-3.5 w-3.5 shrink-0 accent-(--color-neutral)"
              />
              <span className="min-w-0 flex-1">
                <span className="flex flex-wrap items-center gap-x-2 gap-y-0.5">
                  <code className="break-all font-mono text-caption text-primary">{choice.name}</code>
                  <span className={cx('text-caption2', choice.approval === 'none' ? 'text-tertiary' : 'text-warning')}>
                    {choice.approval === 'none' ? 'read-only, runs without asking' : 'asks first'}
                  </span>
                  {choice.source === 'bridge' && <span className="text-caption2 text-tertiary">Triage Bridge</span>}
                </span>
                {choice.description && <span className="mt-0.5 block text-caption2 text-tertiary">{choice.description}</span>}
              </span>
            </label>
          </li>
        ))}
      </ul>
    </div>
  )
}
