import type { ReactNode } from 'react'
import { cx } from '../../lib/cx'

export const INPUT =
  'no-focus-ring w-full rounded-sm border border-stroke-light bg-surface-tertiary px-2.5 py-1.5 text-footnote text-primary outline-none transition-colors placeholder:text-tertiary focus:border-accent'

export function Field({ label, hint, children, className }: { label: string; hint?: string; children: ReactNode; className?: string }) {
  return (
    <label className={cx('block', className)}>
      <span className="mb-1 block text-caption font-medium text-secondary">{label}</span>
      {children}
      {hint && <span className="mt-1 block text-caption2 text-tertiary">{hint}</span>}
    </label>
  )
}

export function Section({ title, aside, children }: { title: string; aside?: ReactNode; children: ReactNode }) {
  return (
    <div className="border-t border-stroke-light pt-4">
      <div className="mb-3 flex items-center justify-between gap-3">
        <h3 className="text-footnote font-semibold text-primary">{title}</h3>
        {aside}
      </div>
      {children}
    </div>
  )
}

export function Check({ checked, onChange, children }: { checked: boolean; onChange: (next: boolean) => void; children: ReactNode }) {
  return (
    <label className="flex cursor-pointer select-none items-start gap-2 text-caption text-secondary">
      <input
        type="checkbox"
        checked={checked}
        onChange={(e) => onChange(e.target.checked)}
        className="mt-0.5 h-3.5 w-3.5 shrink-0 accent-(--color-neutral)"
      />
      <span>{children}</span>
    </label>
  )
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${Math.round(bytes / 1024)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

export function formatTime(iso: string): string {
  const date = new Date(iso)
  return date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
}

export function formatWhen(iso: string): string {
  const date = new Date(iso)
  const today = new Date()
  if (date.toDateString() === today.toDateString()) return formatTime(iso)
  return date.toLocaleDateString([], { month: 'short', day: 'numeric' }) + ' ' + formatTime(iso)
}
