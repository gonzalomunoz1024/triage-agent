import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { cx } from '../../lib/cx'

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
  /**
   * What stands beside the conversation while it is open: the work pane. With room for both it
   * takes the right of the window; without, it lies over the conversation until it is closed.
   */
  pane?: ReactNode
  children: ReactNode
}

/** How close to the end still counts as reading the newest of it. */
const NEAR_END = 220

/**
 * From this much room under the bar, the pane and the conversation stand side by side. It is what
 * a 1280 px window leaves beside the sidebar: less, and the conversation would be squeezed.
 */
const SIDE_BY_SIDE = 1000

/**
 * The session window, the same for every agent: a bar with the title, the conversation, and the
 * prompt box docked at the bottom.
 */
export function Thread({ title, status, actions, picked, composer, size, progress, menu, pane, children }: Props) {
  const scroller = useRef<HTMLDivElement>(null)
  // whether there is room for a pane beside the conversation, measured where the two would stand:
  // the sidebar may be open or not, so the window's own width does not say
  const area = useRef<HTMLDivElement>(null)
  const [wide, setWide] = useState(true)
  useLayoutEffect(() => {
    const under = area.current
    if (!under) return
    const measure = () => setWide(under.clientWidth >= SIDE_BY_SIDE)
    measure()
    if (typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(measure)
    observer.observe(under)
    return () => observer.disconnect()
  }, [])
  const covered = !!pane && !wide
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

      <div ref={area} className="relative flex min-h-0 flex-1">
        {/* under a pane that lies over it, the conversation is out of reach of the keyboard too */}
        <div className="flex min-h-0 min-w-0 flex-1 flex-col" inert={covered}>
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

        {pane && (
          <div
            data-wide={wide}
            className={cx(
              'group/pane min-h-0 bg-surface',
              wide ? 'w-[clamp(24rem,40%,40rem)] shrink-0 border-l border-stroke-light' : 'animate-fade-in absolute inset-0 z-30',
            )}
          >
            {pane}
          </div>
        )}
      </div>
    </div>
  )
}
