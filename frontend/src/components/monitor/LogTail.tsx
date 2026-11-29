import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { cx } from '../../lib/cx'
import { watchApi } from '../../lib/watchApi'
import type { LogLine } from '../../types/watch'
import { clock } from './parts'

/** How many lines the page keeps on screen; the app keeps more, and the cluster keeps them all. */
const MAX_LINES = 1500
const EVERY_MS = 3_000

/**
 * What a watch's pods logged, as the app last read it, carried on as the app reads more. It is not
 * a stream from the cluster: the app reads the logs when it looks, and this shows what it read.
 */
export function LogTail({ watchId }: { watchId: string }) {
  const [lines, setLines] = useState<LogLine[]>([])
  const [pods, setPods] = useState<string[]>([])
  const [pod, setPod] = useState('')
  const [errorsOnly, setErrorsOnly] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const [read, setRead] = useState(false)
  const last = useRef(0)
  const box = useRef<HTMLDivElement>(null)
  /** the view follows the newest line until the person scrolls up to read */
  const following = useRef(true)

  useEffect(() => {
    let stopped = false
    last.current = 0
    setLines([])
    setRead(false)
    const more = async () => {
      try {
        const page = await watchApi.logs(watchId, last.current, pod || undefined)
        if (stopped) return
        last.current = page.last
        setPods(page.pods)
        setProblem(null)
        setRead(true)
        if (page.lines.length > 0) setLines((all) => [...all, ...page.lines].slice(-MAX_LINES))
      } catch (failure) {
        if (!stopped) setProblem(failure instanceof Error ? failure.message : String(failure))
      }
    }
    void more()
    const timer = window.setInterval(() => void more(), EVERY_MS)
    return () => {
      stopped = true
      window.clearInterval(timer)
    }
  }, [watchId, pod])

  const shown = errorsOnly ? lines.filter((line) => line.error) : lines
  useLayoutEffect(() => {
    if (following.current && box.current) box.current.scrollTop = box.current.scrollHeight
  }, [shown.length])

  return (
    <div className="border-t border-stroke-light">
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5 px-4 py-2 text-caption text-secondary">
        <label className="flex min-w-0 items-center gap-1.5">
          <span className="shrink-0 text-tertiary">Pod</span>
          <select
            value={pod}
            onChange={(event) => setPod(event.target.value)}
            aria-label="Show the log of"
            className="no-focus-ring min-w-0 max-w-[16rem] truncate rounded-sm border border-stroke-light bg-surface-tertiary px-1.5 py-1 text-caption text-primary outline-none focus:border-accent"
          >
            <option value="">Every pod</option>
            {pods.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        </label>
        <label className="flex cursor-pointer select-none items-center gap-1.5">
          <input type="checkbox" checked={errorsOnly} onChange={(event) => setErrorsOnly(event.target.checked)} className="h-3.5 w-3.5 accent-(--color-neutral)" />
          Errors only
        </label>
        <span className="ml-auto text-caption2 text-tertiary">{shown.length === 1 ? '1 line' : `${shown.length} lines`}</span>
      </div>
      <div
        ref={box}
        role="log"
        aria-label="Log lines"
        tabIndex={0}
        onScroll={(event) => {
          const el = event.currentTarget
          following.current = el.scrollHeight - el.scrollTop - el.clientHeight < 24
        }}
        className="max-h-80 min-h-16 overflow-y-auto overscroll-contain rounded-b-lg bg-surface-secondary py-2 font-mono text-caption2 leading-[1.55] text-secondary [tab-size:4]"
      >
        {problem && <p className="px-4 text-critical">{problem}</p>}
        {!problem && read && shown.length === 0 && (
          <p className="px-4 font-sans text-caption text-tertiary">
            {lines.length === 0 ? 'Nothing was read yet. The log fills in each time the watch looks.' : 'None of the lines read so far is an error.'}
          </p>
        )}
        {shown.map((line) => (
          <div key={line.seq} className={cx('flex gap-2.5 px-4', line.error && 'bg-critical-tint text-primary')}>
            <span className="shrink-0 tabular-nums text-tertiary">{clock(line.at, true)}</span>
            {!pod && (
              <span className="w-28 shrink-0 truncate text-tertiary" title={line.container ? `${line.pod} (${line.container})` : line.pod}>
                {line.pod}
              </span>
            )}
            <span className="min-w-0 flex-1 whitespace-pre-wrap break-words">{line.text}</span>
          </div>
        ))}
      </div>
    </div>
  )
}
