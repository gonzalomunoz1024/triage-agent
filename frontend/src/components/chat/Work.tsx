import { useState, type ReactNode } from 'react'
import { cx } from '../../lib/cx'
import { Icon } from '../ui/Icons'
import { Spinner } from '../prompt/parts'

interface Props {
  /** "Worked for 6 s", or what is being done right now */
  label: string
  /** a few words after the label: how many steps, the last command */
  detail?: string
  /** still going */
  live?: boolean
  /** shown open whatever the person chose: something in it needs them */
  attention?: boolean
  children: ReactNode
}

/**
 * The work between two things the agent said, folded into one line. It opens to show each step.
 * Something that waits for the person is never folded away.
 */
export function Work({ label, detail, live, attention, children }: Props) {
  const [chosen, setChosen] = useState<boolean | null>(null)
  const open = attention || (chosen ?? false)
  return (
    <div>
      <button
        type="button"
        onClick={() => setChosen(!open)}
        aria-expanded={open}
        disabled={attention}
        className={cx(
          'group flex max-w-full items-center gap-2 rounded-md py-0.5 text-left text-footnote text-secondary transition-colors',
          !attention && 'hover:text-primary',
        )}
      >
        {live ? (
          <Spinner size={12} />
        ) : (
          <Icon name="chevron-down" size={12} className={cx('shrink-0 text-tertiary transition-transform duration-200', !open && '-rotate-90')} />
        )}
        <span className="shrink-0 font-medium">{label}</span>
        {detail && <span className="min-w-0 truncate text-tertiary">{detail}</span>}
      </button>
      {open && <div className="mt-2 space-y-2 border-l border-stroke-light pl-3.5">{children}</div>}
    </div>
  )
}
