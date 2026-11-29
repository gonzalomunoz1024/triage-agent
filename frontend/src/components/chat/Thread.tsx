import { useEffect, useRef, type ReactNode } from 'react'

interface Props {
  title: string
  /** under the title: who answers, and where the session stands */
  status?: ReactNode
  /** on the right of the bar: what can be done with the whole session */
  actions?: ReactNode
  /** what the session was started on; it stays the same for the whole session */
  picked?: ReactNode
  /** the box the person carries the session on with */
  composer: ReactNode
  /** changes when something was said, so the newest is brought into view */
  size: number
  /** changes while the answer grows, so someone reading the end keeps reading it */
  progress: number
  /** the button that brings the sidebar back, while it is out of sight */
  menu?: ReactNode
  children: ReactNode
}

/** How close to the end still counts as reading the newest of it. */
const NEAR_END = 220

/**
 * The session window, the same for every agent: a bar with the title, the conversation, and the
 * prompt box docked at the bottom.
 */
export function Thread({ title, status, actions, picked, composer, size, progress, menu, children }: Props) {
  const scroller = useRef<HTMLDivElement>(null)
  // someone who scrolled up to read is left where they are
  const following = useRef(true)
  const toEnd = () => {
    const area = scroller.current
    if (area) area.scrollTop = area.scrollHeight
  }
  // a message just sent is always shown; what streams in after it only to someone at the end
  useEffect(() => {
    following.current = true
    toEnd()
  }, [size])
  useEffect(() => {
    if (following.current) toEnd()
  }, [progress])
  // the reply box grows when pictures or more lines go into it, which takes room from the chat:
  // someone at the end stays at the end
  useEffect(() => {
    const area = scroller.current
    if (!area || typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(() => {
      if (following.current) toEnd()
    })
    observer.observe(area)
    return () => observer.disconnect()
  }, [])

  return (
    <div className="flex h-full min-h-0 flex-col">
      <header className="flex h-13 shrink-0 items-center gap-2 border-b border-stroke-light px-3 sm:px-5">
        {menu}
        <div className="min-w-0 flex-1">
          <h1 className="truncate text-subheadline font-semibold tracking-tight text-primary" title={title}>
            {title}
          </h1>
          {status && <div className="flex min-w-0 items-center gap-1.5 truncate text-caption text-tertiary">{status}</div>}
        </div>
        {actions && <div className="flex shrink-0 items-center gap-1.5">{actions}</div>}
      </header>

      <div
        ref={scroller}
        onScroll={(event) => {
          const area = event.currentTarget
          following.current = area.scrollHeight - area.scrollTop - area.clientHeight < NEAR_END
        }}
        className="measure-scroll min-h-0 flex-1 overflow-y-auto overflow-x-hidden"
      >
        <div className="measure mx-auto w-full max-w-measure space-y-8 px-4 pb-10 pt-6 sm:px-6">
          {picked && (
            <div className="flex flex-wrap justify-end gap-1.5" aria-label="Picked for this session">
              {picked}
            </div>
          )}
          {children}
        </div>
      </div>

      <div className="shrink-0 px-4 pb-4 sm:px-0">
        <div className="mx-auto w-full max-w-measure sm:px-6">{composer}</div>
      </div>
    </div>
  )
}
