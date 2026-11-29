import type { InputHTMLAttributes, ReactNode } from 'react'
import { cx } from '../../lib/cx'
import { Icon, type IconName } from '../ui/Icons'

/** The small pieces the prompt box and its menus are made of. */

/**
 * A panel that floats from the prompt box's toolbar. It opens downwards from the box on the home
 * page and upwards from the reply box, which sits at the bottom of the page.
 */
export function Popover({
  side,
  align = 'left',
  label,
  wide,
  children,
}: {
  side: 'up' | 'down'
  align?: 'left' | 'right'
  label: string
  wide?: boolean
  children: ReactNode
}) {
  return (
    <div
      role="dialog"
      aria-label={label}
      className={cx(
        'material-menu animate-scale-in absolute z-30 overflow-hidden rounded-xl text-left',
        wide ? 'w-[min(26rem,calc(100vw-2rem))]' : 'w-[min(21rem,calc(100vw-2rem))]',
        side === 'up' ? 'bottom-full mb-2 origin-bottom' : 'top-full mt-2 origin-top',
        align === 'right' ? 'right-0' : 'left-0',
      )}
    >
      {children}
    </div>
  )
}

/** A filled circle with a tick when on, an empty ring when off. */
export function Tick({ on, className }: { on: boolean; className?: string }) {
  return (
    <span
      aria-hidden="true"
      className={cx(
        'flex h-[18px] w-[18px] shrink-0 items-center justify-center rounded-full border transition-colors',
        on ? 'border-accent bg-accent text-white' : 'border-stroke bg-transparent text-transparent',
        className,
      )}
    >
      <Icon name="check" size={11} strokeWidth={2.6} />
    </span>
  )
}

export function Spinner({ size = 14, className }: { size?: number; className?: string }) {
  return (
    <span
      role="img"
      aria-label="Working"
      className={cx('inline-block shrink-0 animate-spin rounded-full border-2 border-stroke border-t-accent', className)}
      style={{ width: size, height: size }}
    />
  )
}

/** The one-line field at the top of a menu. */
export function MenuField({ icon = 'search', className, ...rest }: InputHTMLAttributes<HTMLInputElement> & { icon?: IconName }) {
  return (
    <label className={cx('flex items-center gap-2 border-b border-stroke-light px-3.5 py-2.5 text-tertiary', className)}>
      <Icon name={icon} size={15} className="shrink-0" />
      <input
        type="text"
        autoComplete="off"
        autoCorrect="off"
        autoCapitalize="off"
        spellCheck={false}
        className="no-focus-ring min-w-0 flex-1 bg-transparent text-sm text-primary outline-none placeholder:text-tertiary"
        {...rest}
      />
    </label>
  )
}

/** The quiet line at the bottom of a menu. */
export function MenuNote({ children, className }: { children: ReactNode; className?: string }) {
  return <p className={cx('border-t border-stroke-light px-3.5 py-2.5 text-caption2 text-tertiary', className)}>{children}</p>
}

/** A chip in the prompt box for something that was picked. */
export function Chip({
  icon,
  tone = 'plain',
  title,
  onRemove,
  removeLabel,
  children,
}: {
  icon: ReactNode
  /** outline is for a chip that sits on the page itself, not inside the box */
  tone?: 'plain' | 'accent' | 'warning' | 'outline'
  title?: string
  onRemove?: () => void
  removeLabel?: string
  children: ReactNode
}) {
  return (
    <span
      title={title}
      className={cx(
        'inline-flex max-w-full items-center gap-1.5 rounded-full py-1 pl-2.5 text-caption font-medium',
        onRemove ? 'pr-1' : 'pr-2.5',
        tone === 'accent' && 'bg-accent-tint text-accent',
        tone === 'warning' && 'bg-warning-tint text-warning',
        tone === 'plain' && 'bg-surface-secondary text-primary',
        tone === 'outline' && 'border border-stroke-light bg-surface text-primary',
      )}
    >
      <span className="flex shrink-0 items-center">{icon}</span>
      <span className="flex min-w-0 items-center gap-1 truncate">{children}</span>
      {onRemove && (
        <button
          type="button"
          onClick={onRemove}
          aria-label={removeLabel}
          className="flex h-4 w-4 shrink-0 items-center justify-center rounded-full opacity-60 transition-opacity hover:bg-black/10 hover:opacity-100 dark:hover:bg-white/15"
        >
          <Icon name="close" size={10} strokeWidth={2.4} />
        </button>
      )}
    </span>
  )
}

/** A button in the box's toolbar that opens a menu. */
export function ToolbarButton({
  icon,
  label,
  count,
  open,
  onClick,
  disabled,
  title,
  dot,
  compact,
}: {
  icon: IconName
  label: string
  /** a small mark beside the label: something about it changed */
  dot?: boolean
  /** icon and count only: the row is shared with a long label */
  compact?: boolean
  /** how many are picked; shown when above zero */
  count?: number
  open: boolean
  onClick: () => void
  disabled?: boolean
  title?: string
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      disabled={disabled}
      aria-haspopup="dialog"
      aria-expanded={open}
      aria-label={count ? `${label}, ${count} picked` : dot ? `${label}, changed` : label}
      title={title}
      className={cx(
        'flex h-8 min-w-0 shrink-0 items-center gap-1.5 rounded-full px-2.5 text-caption font-medium transition-colors active:scale-[0.97]',
        open ? 'bg-surface-secondary text-primary' : 'text-secondary hover:bg-surface-secondary hover:text-primary',
      )}
    >
      <Icon name={icon} size={15} />
      {!compact && <span className="hidden max-w-32 truncate whitespace-nowrap sm:inline">{label}</span>}
      {dot && <span aria-hidden="true" className="h-1.5 w-1.5 shrink-0 rounded-full bg-warning" />}
      {!!count && <span className="rounded-full bg-accent px-1.5 text-caption2 font-semibold leading-4 text-white">{count}</span>}
    </button>
  )
}
