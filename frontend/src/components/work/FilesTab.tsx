import { useState } from 'react'
import { cx } from '../../lib/cx'
import { body, linesRead, shownOutput } from '../../lib/steps'
import { fileSummary, readText, type FileEntry } from '../../lib/work'
import { DiffLines, Lines } from '../Lines'
import { CopyButton } from '../ui/CopyButton'
import { Icon } from '../ui/Icons'
import { Empty, Path } from './parts'

/** What the agent was given the last time it read the file, as the chat shows a read. */
function LastRead({ entry }: { entry: FileEntry }) {
  if (!entry.lastRead) return null
  const which = linesRead(entry.lastRead)
  return (
    <div className="min-w-0">
      <div className="text-caption text-tertiary">As the agent last read it{which ? `, ${which}` : ''}</div>
      <Lines columns ends="start" className="text-primary/75" text={readText(entry.lastRead) || '(empty)'} />
    </div>
  )
}

/** The last change the agent made to the file, as the chat shows a change. */
function LastChange({ entry }: { entry: FileEntry }) {
  if (!entry.lastChange) return null
  return (
    <div className="min-w-0">
      <div className="text-caption text-tertiary">{entry.edits + entry.writes > 1 ? 'The last change the agent made' : 'The change the agent made'}</div>
      <DiffLines text={body(entry.lastChange) || '(no output)'} />
    </div>
  )
}

function FileRow({ entry }: { entry: FileEntry }) {
  const [open, setOpen] = useState(false)
  const nothing = !entry.lastRead && !entry.lastChange
  return (
    <li data-file={entry.path} className="min-w-0">
      <div className="flex items-start gap-1">
        <button type="button" onClick={() => setOpen(!open)} aria-expanded={open} className="group flex min-w-0 flex-1 items-start gap-2 rounded-sm py-1 text-left">
          <Icon name="chevron-down" size={12} className={cx('mt-[3.5px] shrink-0 text-tertiary transition-transform duration-200', !open && '-rotate-90')} />
          <span className="min-w-0 flex-1 text-code">
            <Path path={entry.path} className="text-code text-primary group-hover:underline group-hover:decoration-stroke group-hover:underline-offset-2" />
            <span className="block text-caption text-tertiary">
              {fileSummary(entry)}
              {entry.refusals > 0 && !nothing ? `, ${entry.refusals === 1 ? 'one try' : `${entry.refusals} tries`} did not go through` : ''}
            </span>
          </span>
        </button>
        <CopyButton text={entry.path} label={`Copy the path ${entry.path}`} />
      </div>
      {open && (
        <div className="min-w-0 space-y-3 pb-2 pl-5 pt-1">
          {/* whichever happened last is first */}
          {entry.changedAt > entry.readAt ? (
            <>
              <LastChange entry={entry} />
              <LastRead entry={entry} />
            </>
          ) : (
            <>
              <LastRead entry={entry} />
              <LastChange entry={entry} />
            </>
          )}
          {nothing && entry.lastRefusal && (
            <div className="min-w-0">
              <div className="text-caption text-tertiary">Why it was not opened</div>
              <Lines columns={false} ends="start" className="text-primary" text={shownOutput(entry.lastRefusal)} />
            </div>
          )}
          {nothing && !entry.lastRefusal && <p className="text-caption text-tertiary">Nothing came back for it yet.</p>}
        </div>
      )}
    </li>
  )
}

/** The files the agent opened in the session, the one touched last first. */
export function FilesTab({ files }: { files: FileEntry[] }) {
  if (files.length === 0) return <Empty icon="document">The agent has not opened a file in this session yet.</Empty>
  return (
    <ul aria-label="Files of this session" className="space-y-1">
      {files.map((entry) => (
        <FileRow key={entry.path} entry={entry} />
      ))}
    </ul>
  )
}
