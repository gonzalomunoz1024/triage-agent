import { useEffect, useRef, type ReactNode } from 'react'
import type { Run, Session } from '../types/triage'
import { TurnCard } from './TurnCard'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'

interface Props {
  session: Session
  /** the box the person carries the session on with */
  composer: ReactNode
  onBack: () => void
  onNew: () => void
  onDecide: (run: Run, callId: string, approve: boolean) => void
  onAnswer: (run: Run, callId: string, text: string) => void
}

/** How close to the end of the page still counts as reading the newest of it. */
const NEAR_END = 260

/** One session, oldest message first, with the box to carry it on under it. */
export function SessionView({ session, composer, onBack, onNew, onDecide, onAnswer }: Props) {
  const end = useRef<HTMLDivElement>(null)
  // someone who scrolled up to read is left where they are
  const following = useRef(true)
  useEffect(() => {
    const onScroll = () => {
      following.current = window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - NEAR_END
    }
    window.addEventListener('scroll', onScroll, { passive: true })
    return () => window.removeEventListener('scroll', onScroll)
  }, [])

  const last = session.runs[session.runs.length - 1]
  const size = session.runs.length
  const progress = last?.events.length ?? 0
  // a message just sent is always shown; what streams in after it only to someone at the end
  useEffect(() => {
    following.current = true
    end.current?.scrollIntoView({ block: 'end' })
  }, [session.key, size])
  useEffect(() => {
    if (following.current) end.current?.scrollIntoView({ block: 'end' })
  }, [progress])

  return (
    <div className="space-y-6">
      <div className="flex items-center gap-2">
        <Button variant="ghost" size="sm" onClick={onBack} className="-ml-2 shrink-0">
          <Icon name="arrow-left" size={14} />
          Sessions
        </Button>
        <h1 className="min-w-0 flex-1 truncate text-subheadline font-semibold tracking-tight text-primary" title={session.title}>
          {session.title}
        </h1>
        <Button variant="capsule" size="sm" onClick={onNew} className="shrink-0 bg-surface">
          <Icon name="plus" size={13} />
          New session
        </Button>
      </div>

      {session.runs.map((run) => (
        <TurnCard key={run.key} run={run} onDecide={(callId, approve) => onDecide(run, callId, approve)} onAnswer={(callId, text) => onAnswer(run, callId, text)} />
      ))}

      <div className="sticky bottom-4 z-10">{composer}</div>
      <div ref={end} className="h-px scroll-mb-6" />
    </div>
  )
}
