import { Fragment, type ReactNode } from 'react'
import { cx } from '../../lib/cx'
import type { ChangeStatus } from '../../types/changes'
import { Icon, type IconName } from '../ui/Icons'

/** What a tab says when it has nothing to show, in a sentence. */
export function Empty({ icon, children }: { icon: IconName; children: ReactNode }) {
  return (
    <div className="flex flex-col items-center gap-3 px-4 py-14 text-center">
      <Icon name={icon} size={22} className="text-tertiary opacity-60" />
      <p className="max-w-[26rem] text-footnote text-secondary">{children}</p>
    </div>
  )
}

/** A sentence about something that did not work, where the thing itself would have been. */
export function Note({ tone, className, children }: { tone: 'warning' | 'critical'; className?: string; children: ReactNode }) {
  return (
    <p role="alert" className={cx('flex items-start gap-2 rounded-md px-3 py-2 text-caption text-primary', tone === 'warning' ? 'bg-warning-tint' : 'bg-critical-tint', className)}>
      <Icon name="warning" size={14} className={cx('mt-px shrink-0', tone === 'warning' ? 'text-warning' : 'text-critical')} />
      <span className="min-w-0 break-words">{children}</span>
    </p>
  )
}

/** A path in mono that wraps at its slashes before it wraps anywhere else, and is never cut short. */
export function Path({ path, className }: { path: string; className?: string }) {
  const parts = path.split('/')
  return (
    <code className={cx('font-mono [overflow-wrap:anywhere]', className)}>
      {parts.map((part, index) => (
        <Fragment key={index}>
          {part}
          {index < parts.length - 1 && (
            <>
              /<wbr />
            </>
          )}
        </Fragment>
      ))}
    </code>
  )
}

/** The colour of the word that says what happened to a changed file. */
export const STATUS_TONE: Record<ChangeStatus, string> = {
  modified: 'text-secondary',
  renamed: 'text-secondary',
  added: 'text-healthy',
  untracked: 'text-healthy',
  deleted: 'text-critical',
  conflicted: 'text-warning',
}

/** Lines put in and taken out, the way a diff is summed up. */
export function Tally({ additions, deletions, className }: { additions?: number | null; deletions?: number | null; className?: string }) {
  if (additions == null && deletions == null) return null
  return (
    <span className={cx('shrink-0 whitespace-nowrap text-caption font-medium tabular-nums', className)}>
      <span className="sr-only">
        {additions ?? 0} added, {deletions ?? 0} removed
      </span>
      <span aria-hidden="true" className="text-healthy">
        +{additions ?? 0}
      </span>{' '}
      <span aria-hidden="true" className="text-critical">
        −{deletions ?? 0}
      </span>
    </span>
  )
}
