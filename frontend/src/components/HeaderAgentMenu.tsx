import { useEffect, useRef, useState } from 'react'
import type { AgentOption } from '../hooks/useAgent'
import { cx } from '../lib/cx'
import { AgentMenu, Waiting } from './prompt/AgentMenu'
import { Popover } from './prompt/parts'
import { Icon } from './ui/Icons'

interface Props {
  options: AgentOption[]
  agent: string
  onAgent: (id: string) => void
}

/**
 * Who answers, chosen from the header. The prompt box has the same choice; this one is for a page
 * that has no prompt box, such as Devin's.
 */
export function HeaderAgentMenu({ options, agent, onAgent }: Props) {
  const [open, setOpen] = useState(false)
  const root = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (!open) return
    const onDown = (event: MouseEvent) => {
      if (root.current && !root.current.contains(event.target as Node)) setOpen(false)
    }
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setOpen(false)
    }
    document.addEventListener('mousedown', onDown)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', onDown)
      document.removeEventListener('keydown', onKey)
    }
  }, [open])

  const chosen = options.find((option) => option.id === agent)
  const elsewhere = options.reduce((count, option) => count + (option.id === agent ? 0 : (option.waiting ?? 0)), 0)
  return (
    <div ref={root} className="relative">
      <button
        type="button"
        onClick={() => setOpen(!open)}
        aria-haspopup="dialog"
        aria-expanded={open}
        title="Agent"
        className={cx(
          'flex h-8 items-center gap-1.5 rounded-full px-2.5 text-sm transition-colors',
          open ? 'bg-surface-secondary text-primary' : 'text-secondary hover:bg-surface-secondary hover:text-primary',
        )}
      >
        <span className="font-medium">{chosen?.label ?? 'Agent'}</span>
        {elsewhere > 0 && <Waiting count={elsewhere} />}
        <Icon name="chevron-down" size={11} className="shrink-0" />
      </button>
      {open && (
        <Popover side="down" label="Agent">
          <AgentMenu
            options={options}
            agent={agent}
            onAgent={(id) => {
              setOpen(false)
              onAgent(id)
            }}
            models={[]}
            model=""
            onModel={() => undefined}
            agentsOnly
          />
        </Popover>
      )}
    </div>
  )
}
