import { useEffect, type ReactNode } from 'react'
import { IconButton } from './ui/Button'
import { Icon } from './ui/Icons'

/**
 * Everything about how the app is set up, kept off the home page: the checks, the workspace, the
 * cluster logins and the bridge. It slides in from the right when the status in the sidebar is
 * clicked.
 */
export function SetupDrawer({ open, onClose, children }: { open: boolean; onClose: () => void; children: ReactNode }) {
  useEffect(() => {
    if (!open) return
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !event.defaultPrevented) onClose()
    }
    document.addEventListener('keydown', onKey)
    // the page behind does not scroll while the drawer is over it
    const overflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => {
      document.removeEventListener('keydown', onKey)
      document.body.style.overflow = overflow
    }
  }, [open, onClose])

  if (!open) return null
  return (
    <div className="fixed inset-0 z-50">
      <div className="material-scrim animate-fade-in-slow absolute inset-0" onClick={onClose} aria-hidden="true" />
      <aside
        role="dialog"
        aria-modal="true"
        aria-label="Setup and status"
        className="animate-slide-in-right absolute inset-y-0 right-0 flex w-[min(27rem,100vw)] flex-col bg-surface-secondary shadow-lg"
      >
        <div className="flex h-14 shrink-0 items-center justify-between border-b border-stroke-light bg-surface px-5">
          <h2 className="text-subheadline font-semibold tracking-tight text-primary">Setup and status</h2>
          <IconButton label="Close" onClick={onClose} autoFocus>
            <Icon name="close" size={16} />
          </IconButton>
        </div>
        <div className="min-h-0 flex-1 space-y-5 overflow-y-auto p-5">{children}</div>
      </aside>
    </div>
  )
}
