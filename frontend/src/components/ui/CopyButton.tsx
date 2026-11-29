import { useEffect, useState } from 'react'
import { cx } from '../../lib/cx'
import { Icon } from './Icons'

/** A small button that copies a line of text, and shows for a moment that it did. */
export function CopyButton({ text, label, className }: { text: string; label: string; className?: string }) {
  const [copied, setCopied] = useState(false)
  useEffect(() => {
    if (!copied) return
    const timer = window.setTimeout(() => setCopied(false), 1500)
    return () => window.clearTimeout(timer)
  }, [copied])
  return (
    <button
      type="button"
      aria-label={label}
      title={copied ? 'Copied' : label}
      onClick={(event) => {
        // it often sits in a row that opens on a click
        event.stopPropagation()
        void navigator.clipboard?.writeText(text)
        setCopied(true)
      }}
      className={cx(
        'flex h-6 w-6 shrink-0 items-center justify-center rounded-sm text-tertiary transition-colors hover:bg-surface-secondary hover:text-primary',
        className,
      )}
    >
      <Icon name={copied ? 'check' : 'copy'} size={13} className={copied ? 'text-healthy' : undefined} />
    </button>
  )
}
