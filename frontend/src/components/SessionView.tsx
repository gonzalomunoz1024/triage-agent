import { useEffect, useRef, type ReactNode } from 'react'
import type { Run, Session } from '../types/triage'
import { Chip } from './prompt/parts'
import { TurnCard } from './TurnCard'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'

interface Props {
  session: Session
  /** the box the person carries the session on with */
  composer: ReactNode
  /** the name of each skill by its id */
  skillNames?: Record<string, string>
  onBack: () => void
  onNew: () => void
  onDecide: (run: Run, callId: string, approve: boolean) => void
  onAnswer: (run: Run, callId: string, text: string) => void
}

/** How close to the end of the page still counts as reading the newest of it. */
const NEAR_END = 260

/** One session, oldest message first, with the box to carry it on under it. */
export function SessionView({ session, composer, skillNames, onBack, onNew, onDecide, onAnswer }: Props) {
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

  const { repos, clusters } = session.picks
  return (
    <div className="space-y-6">
      <div>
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
        {repos.length + clusters.length > 0 && (
          // what this session was started on; it stays the same for the whole session
          <div className="mt-3 flex flex-wrap gap-1.5" aria-label="Picked for this session">
            {repos.map((repo) => (
              <Chip key={`repo:${repo.name}`} tone="outline" icon={<Icon name="branch" size={12} />} title={`Repository ${repo.name}`}>
                <span className="truncate">{repo.name}</span>
                {repo.branch && <span className="truncate font-mono text-caption2 font-normal opacity-70">{repo.branch}</span>}
              </Chip>
            ))}
            {clusters.map((cluster) => (
              <Chip key={`cluster:${cluster.context}`} tone="outline" icon={<Icon name="cube" size={12} />} title={`Cluster ${cluster.name}`}>
                <span className="truncate">{cluster.name}</span>
              </Chip>
            ))}
          </div>
        )}
      </div>

      {session.runs.map((run) => (
        <TurnCard
          key={run.key}
          run={run}
          skillNames={skillNames}
          onDecide={(callId, approve) => onDecide(run, callId, approve)}
          onAnswer={(callId, text) => onAnswer(run, callId, text)}
        />
      ))}

      <div className="sticky bottom-4 z-10">{composer}</div>
      <div ref={end} className="h-px scroll-mb-6" />
    </div>
  )
}
