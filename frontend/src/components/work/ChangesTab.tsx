import { useState } from 'react'
import type { Changes } from '../../hooks/useChanges'
import { cx } from '../../lib/cx'
import { listed, STATUS_WORD } from '../../lib/work'
import type { ChangedFile, RepoChanges } from '../../types/changes'
import { UnifiedDiff } from '../Lines'
import { Spinner } from '../prompt/parts'
import { CopyButton } from '../ui/CopyButton'
import { Icon } from '../ui/Icons'
import { Empty, Note, Path, STATUS_TONE, Tally } from './parts'

/** A repository with this many changed files or fewer shows every change at once. */
const OPEN_UP_TO = 3

const files = (count: number) => `${count} ${count === 1 ? 'file' : 'files'} changed`

function Change({ file, withDiffs, loading }: { file: ChangedFile; withDiffs: boolean; loading: boolean }) {
  if (file.binary) return <p className="text-caption text-tertiary">Binary file</p>
  if (file.diff == null) {
    // the list came without the changes themselves, and they are being read now
    if (!withDiffs) {
      return (
        <p role="status" className="flex items-center gap-2 text-caption text-tertiary">
          {loading && <Spinner size={11} />}
          Reading the change…
        </p>
      )
    }
    return <p className="text-caption text-tertiary">There are no lines to show for this change.</p>
  }
  return (
    <>
      {file.diff.trim() ? <UnifiedDiff text={file.diff} /> : <p className="text-caption text-tertiary">No lines changed.</p>}
      {file.truncated && <p className="mt-1.5 text-caption text-tertiary">The rest of this change is not shown.</p>}
    </>
  )
}

function FileRow({ repo, file, open, onToggle, withDiffs, loading }: { repo: string; file: ChangedFile; open: boolean; onToggle: () => void; withDiffs: boolean; loading: boolean }) {
  // the agent, and a message to it, name a file from the workspace folder down
  const whole = `${repo}/${file.path}`
  return (
    <li data-change={file.path} data-status={file.status} className="min-w-0">
      <div className="flex items-start gap-1">
        <button
          type="button"
          onClick={onToggle}
          aria-expanded={open}
          className="group flex min-w-0 flex-1 items-baseline gap-2 rounded-sm py-1 text-left"
        >
          <Icon name="chevron-down" size={12} className={cx('mt-[3.5px] shrink-0 self-start text-tertiary transition-transform duration-200', !open && '-rotate-90')} />
          <span className={cx('w-[3.75rem] shrink-0 text-caption font-medium', STATUS_TONE[file.status])}>{STATUS_WORD[file.status]}</span>
          <span className="min-w-0 flex-1 text-code">
            <Path path={file.path} className="text-code text-primary group-hover:underline group-hover:decoration-stroke group-hover:underline-offset-2" />
            {file.from && (
              <span className="block text-caption text-tertiary">
                was <Path path={file.from} />
              </span>
            )}
          </span>
          <Tally additions={file.additions} deletions={file.deletions} />
        </button>
        <CopyButton text={whole} label={`Copy the path ${whole}`} />
      </div>
      {open && (
        <div className="min-w-0 pb-2 pl-5">
          <Change file={file} withDiffs={withDiffs} loading={loading} />
        </div>
      )}
    </li>
  )
}

/** A repository has something a pull request could be made of, or one under way. */
export const deliverable = (repo: RepoChanges): boolean => !repo.problem && (repo.files.length > 0 || repo.unpushed > 0 || repo.ownBranch)

function Repo({
  repo,
  chosen,
  onToggle,
  withDiffs,
  loading,
  onPullRequest,
}: {
  repo: RepoChanges
  chosen: Record<string, boolean>
  onToggle: (key: string, open: boolean) => void
  withDiffs: boolean
  loading: boolean
  onPullRequest?: (repo: string) => void
}) {
  const few = repo.files.length <= OPEN_UP_TO
  const waiting = repo.unpushed
  return (
    <section aria-label={`Changes in ${repo.name}`} data-repo={repo.name} className="min-w-0">
      <header className="flex flex-wrap items-center gap-x-2 gap-y-1">
        <h3 className="flex min-w-0 items-baseline gap-2 text-footnote font-semibold text-primary">
          <span className="break-all">{repo.name}</span>
          {repo.branch && <code className="break-all font-mono text-caption font-normal text-secondary">{repo.branch}</code>}
        </h3>
        <span className="ml-auto flex items-center gap-2.5">
          {repo.files.length > 0 && (
            <span className="flex items-baseline gap-2 text-caption text-secondary">
              {files(repo.files.length)}
              {/* a sum of nothing, as for pictures alone, says nothing */}
              {repo.additions + repo.deletions > 0 && <Tally additions={repo.additions} deletions={repo.deletions} />}
            </span>
          )}
          {onPullRequest && deliverable(repo) && (
            <button
              type="button"
              data-pull-request={repo.name}
              title={`Commit, push and open a pull request for ${repo.name}, one step at a time`}
              onClick={() => onPullRequest(repo.name)}
              className="inline-flex h-7 shrink-0 select-none items-center gap-1.5 rounded-full border border-stroke-light px-2.5 text-caption font-medium text-primary transition-all duration-150 hover:bg-surface-secondary active:scale-[0.97]"
            >
              <Icon name="branch" size={13} className="text-secondary" />
              Pull request
            </button>
          )}
        </span>
      </header>
      {waiting > 0 && (
        <p className="mt-0.5 text-caption text-tertiary">
          {repo.ownBranch
            ? `${waiting} ${waiting === 1 ? 'commit waits' : 'commits wait'} to be pushed`
            : `${waiting} ${waiting === 1 ? 'commit' : 'commits'} not pushed${repo.upstream ? ` to ${repo.upstream}` : ''}`}
        </p>
      )}
      {repo.problem ? (
        <Note tone="warning" className="mt-2">
          {repo.problem}
        </Note>
      ) : repo.files.length === 0 ? (
        <p className="mt-1.5 text-caption text-tertiary">
          {repo.ownBranch && waiting === 0 ? 'Nothing is changed since the last commit on this branch.' : 'Nothing is changed since the last commit.'}
        </p>
      ) : (
        <ul className="mt-1.5">
          {repo.files.map((file) => {
            const key = `${repo.name}/${file.path}`
            const open = chosen[key] ?? few
            return <FileRow key={file.path} repo={repo.name} file={file} open={open} onToggle={() => onToggle(key, !open)} withDiffs={withDiffs} loading={loading} />
          })}
        </ul>
      )}
      {repo.truncated && <p className="mt-1.5 text-caption text-tertiary">More files changed than are listed.</p>}
    </section>
  )
}

interface Props {
  /** the repositories of the session, in the order they are shown */
  repos: string[]
  state: Changes
  /** the person asked to make a pull request of what is changed in this repository */
  onPullRequest?: (repo: string) => void
}

/**
 * What is different in the session's repositories right now, compared with their last commit:
 * each changed file with what happened to it, and the change itself.
 */
export function ChangesTab({ repos, state, onPullRequest }: Props) {
  // which changes the person opened or folded themselves; the rest follow how many there are
  const [chosen, setChosen] = useState<Record<string, boolean>>({})
  if (repos.length === 0) {
    return <Empty icon="branch">This session has no repository. What an agent changes in one shows here.</Empty>
  }
  const { changes, problem, loading, withDiffs } = state
  const trouble = problem && (
    <Note tone="warning">
      {problem.unreachable
        ? 'The app is not answering, so what changed cannot be read right now. It is asked again when the agent does something, or with the button above.'
        : `What changed could not be read: ${problem.message}`}
    </Note>
  )
  if (!changes) {
    return (
      trouble || (
        <p role="status" className="flex items-center gap-2 py-6 text-footnote text-secondary">
          <Spinner size={12} />
          Reading what changed…
        </p>
      )
    )
  }
  // in the order of the session; a repository the app did not answer for is simply not there
  const shown = [...repos.flatMap((name) => changes.repos.filter((repo) => repo.name === name)), ...changes.repos.filter((repo) => !repos.includes(repo.name))]
  // a repository with commits that wait, or on a branch for a pull request, still has something to do
  const quiet = shown.every((repo) => !repo.problem && !deliverable(repo))
  return (
    <div className="space-y-6">
      {trouble}
      {quiet ? (
        <Empty icon="check">Nothing is changed in {listed(shown.length > 0 ? shown.map((repo) => repo.name) : repos)} since the last commit.</Empty>
      ) : (
        shown.map((repo) => (
          <Repo
            key={repo.name}
            repo={repo}
            chosen={chosen}
            onToggle={(key, open) => setChosen((current) => ({ ...current, [key]: open }))}
            withDiffs={withDiffs}
            loading={loading}
            onPullRequest={onPullRequest}
          />
        ))
      )}
    </div>
  )
}
