import { useState } from 'react'
import { IconButton } from './ui/Button'
import { Icon } from './ui/Icons'

/** Icon-only copy button — flashes a check on copy. */
export function CopyIconButton({ text, label = 'Copy' }: { text: string; label?: string }) {
  const [copied, setCopied] = useState(false)
  return (
    <IconButton
      label={label}
      className="h-7 w-7 shrink-0"
      onClick={() => {
        void navigator.clipboard?.writeText(text)
        setCopied(true)
        setTimeout(() => setCopied(false), 1400)
      }}
    >
      <Icon name={copied ? 'check' : 'copy'} size={13} className={copied ? 'text-healthy' : 'text-tertiary'} />
    </IconButton>
  )
}
