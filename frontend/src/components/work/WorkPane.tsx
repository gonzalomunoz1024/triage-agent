import { useEffect, useRef, useState, type KeyboardEvent } from 'react'
import type { Changes } from '../../hooks/useChanges'
import { cx } from '../../lib/cx'
import { changedFiles, type SessionWork } from '../../lib/work'
import type { Session } from '../../types/triage'
import { Spinner } from '../prompt/parts'
import { Icon } from '../ui/Icons'
import { ChangesTab } from './ChangesTab'
import { CommandsTab } from './CommandsTab'
import { FilesTab } from './FilesTab'
import { PullRequestSheet } from './PullRequestSheet'

export type WorkTab = 'changes' | 'commands' | 'files'
export const WORK_TABS: WorkTab[] = ['changes', 'commands', 'files']
const TAB_NAME: Record<WorkTab, string> = { changes: 'Changes', commands: 'Commands', files: 'Files' }

interface Props {
  /** the session the pane stands beside */
  session: Session
  /** what the session holds, as the pane reads it */
  work: SessionWork
  /** what git says is uncommitted in the session's repositories */
  changes: Changes
  tab: WorkTab
  onTab: (tab: WorkTab) => void
  onClose: () => void
  /** the person just opened it: the chosen tab takes the keyboard, so Escape and the arrows work at once */
  takeFocus?: boolean
}

/** A button of the pane's bar: round, quiet, the size of the ones in the session's bar. */
const BAR_BUTTON = 'flex h-8 w-8 shrink-0 items-center justify-center rounded-full text-tertiary transition-colors hover:bg-surface-secondary hover:text-primary'

/**
 * The work pane beside a session: what the agent changed, ran and read, each on a tab of its own.
 * The chat tells the story; this is the state of things.
 */
export function WorkPane({ session, work, changes, tab, onTab, onClose, takeFocus }: Props) {
  const tabs = useRef<Record<WorkTab, HTMLButtonElement | null>>({ changes: null, commands: null, files: null })
  /** the repository whose changes are on their way to a pull request, while that sheet is open */
  const [delivering, setDelivering] = useState<{ session: string; repo: string } | null>(null)
  // the sheet belongs to one session's repository: another session opens without it
  const sheetFor = delivering && delivering.session === session.key && tab === 'changes' ? delivering.repo : null
  const root = useRef<HTMLElement>(null)
  const closeSheet = () => {
    const repo = delivering?.repo
    setDelivering(null)
    // back to the button it was opened with, once the pane under it can take the keyboard again
    window.requestAnimationFrame(() => {
      const opener = [...(root.current?.querySelectorAll<HTMLButtonElement>('button[data-pull-request]') ?? [])].find((button) => button.dataset.pullRequest === repo)
      ;(opener ?? tabs.current[tab])?.focus()
    })
  }
  useEffect(() => {
    if (takeFocus) tabs.current[tab]?.focus()
    // only when it opens: a tab picked later already has the keyboard
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [takeFocus])

  const counts: Record<WorkTab, number | undefined> = {
    changes: changes.changes ? changedFiles(changes.changes) : undefined,
    commands: work.commands.length,
    files: work.files.length,
  }
  const move = (event: KeyboardEvent, from: WorkTab) => {
    const at = WORK_TABS.indexOf(from)
    const to =
      event.key === 'ArrowRight' ? WORK_TABS[(at + 1) % WORK_TABS.length]
      : event.key === 'ArrowLeft' ? WORK_TABS[(at + WORK_TABS.length - 1) % WORK_TABS.length]
      : event.key === 'Home' ? WORK_TABS[0]
      : event.key === 'End' ? WORK_TABS[WORK_TABS.length - 1]
      : undefined
    if (!to) return
    event.preventDefault()
    onTab(to)
    tabs.current[to]?.focus()
  }

  return (
    <aside
      ref={root}
      aria-label="Work"
      className="relative flex h-full min-h-0 min-w-0 flex-col bg-surface"
      onKeyDown={(event) => {
        if (event.key === 'Escape' && !event.defaultPrevented) {
          event.preventDefault()
          onClose()
        }
      }}
    >
      {/* under the pull request sheet, the pane is out of reach of the keyboard too */}
      <div inert={!!sheetFor} className="flex h-12 shrink-0 items-center gap-1 border-b border-stroke-light px-2.5">
        {/* over the chat, the way back is said in words; beside it, a small close button is enough */}
        <button
          type="button"
          onClick={onClose}
          className="mr-1 flex shrink-0 items-center gap-1.5 rounded-full py-1.5 pl-2 pr-3 text-footnote font-medium text-secondary transition-colors hover:bg-surface-secondary hover:text-primary group-data-[wide=true]/pane:hidden"
        >
          <Icon name="arrow-left" size={14} />
          Back to the chat
        </button>
        <div role="tablist" aria-label="Work" className="flex min-w-0 items-center gap-0.5">
          {WORK_TABS.map((name) => {
            const selected = name === tab
            const count = counts[name]
            return (
              <button
                key={name}
                ref={(element) => {
                  tabs.current[name] = element
                }}
                type="button"
                role="tab"
                id={`work-tab-${name}`}
                aria-selected={selected}
                aria-controls="work-panel"
                tabIndex={selected ? 0 : -1}
                onClick={() => onTab(name)}
                onKeyDown={(event) => move(event, name)}
                className={cx(
                  'flex items-center gap-1.5 rounded-full px-3 py-1.5 text-footnote font-medium transition-colors',
                  selected ? 'bg-surface-secondary text-primary' : 'text-secondary hover:text-primary',
                )}
              >
                {TAB_NAME[name]}
                {count !== undefined && count > 0 && <span className={cx('text-caption font-normal tabular-nums', selected ? 'text-secondary' : 'text-tertiary')}>{count}</span>}
              </button>
            )
          })}
        </div>
        <div className="ml-auto flex shrink-0 items-center">
          {tab === 'changes' && work.repos.length > 0 && (
            <button type="button" aria-label="Read the changes again" title="Read the changes again" onClick={changes.refresh} disabled={changes.loading} className={BAR_BUTTON}>
              {changes.loading ? <Spinner size={13} /> : <Icon name="refresh" size={15} />}
            </button>
          )}
          <button type="button" aria-label="Close the work pane" title="Close the work pane" onClick={onClose} className={cx(BAR_BUTTON, 'group-data-[wide=false]/pane:hidden')}>
            <Icon name="close" size={15} />
          </button>
        </div>
      </div>

      {/* the pane scrolls as one; nothing inside it scrolls up and down by itself */}
      <div
        role="tabpanel"
        id="work-panel"
        aria-labelledby={`work-tab-${tab}`}
        tabIndex={0}
        inert={!!sheetFor}
        className="min-h-0 flex-1 overflow-y-auto overflow-x-hidden px-4 pb-10 pt-4 focus-visible:-outline-offset-2"
      >
        {tab === 'changes' && <ChangesTab repos={work.repos} state={changes} onPullRequest={(repo) => setDelivering({ session: session.key, repo })} />}
        {tab === 'commands' && <CommandsTab commands={work.commands} />}
        {tab === 'files' && <FilesTab files={work.files} />}
      </div>
      {sheetFor && (
        <PullRequestSheet
          key={`${session.key}/${sheetFor}`}
          name={sheetFor}
          repo={changes.changes?.repos.find((repo) => repo.name === sheetFor)}
          session={session}
          onChanged={changes.refresh}
          onClose={closeSheet}
        />
      )}
    </aside>
  )
}
