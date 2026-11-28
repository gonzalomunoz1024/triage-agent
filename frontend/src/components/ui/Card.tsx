import type { ReactNode } from 'react'
import { cx } from '../../lib/cx'

/** The one content surface: hairline border, card shadow, 16px radius. */
export function Card({ title, action, children, className }: { title?: string; action?: ReactNode; children: ReactNode; className?: string }) {
  return (
    <section className={cx('rounded-lg border border-stroke-light bg-surface shadow-card', className)}>
      {title && (
        <div className="flex items-center justify-between gap-3 px-5 pt-4">
          <h2 className="text-footnote font-semibold uppercase tracking-wide text-tertiary">{title}</h2>
          {action}
        </div>
      )}
      <div className="p-5">{children}</div>
    </section>
  )
}
