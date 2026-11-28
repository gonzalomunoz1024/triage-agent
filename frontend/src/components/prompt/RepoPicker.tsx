import { useEffect, useId, useState } from 'react'
import { api } from '../../lib/api'
import { cx } from '../../lib/cx'
import type { PicksState } from '../../hooks/usePicks'
import type { Repo, RepoBranches, WorkspaceStatus } from '../../types/triage'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { MenuField, MenuNote, Spinner, Tick } from './parts'

interface Props {
  workspace: WorkspaceStatus | null
  picks: PicksState
  /** open on the branches of this repository instead of on the list */
  branchesOf?: string | null
}

/** A clone URL or owner/name: something that can be fetched, as opposed to a word to search for. */
const looksLikeARepository = (text: string) => /^[\w.-]+\/[\w./-]+$/.test(text) || /^(https?:\/\/|ssh:\/\/|file:\/\/|git@)\S+$/.test(text)

function line(repo: Repo, state: PicksState['states'][string] | undefined): { text: string; warn?: boolean } {
  if (state?.busy === 'switching') return { text: 'Switching branch and pulling…' }
  if (state?.busy === 'pulling') return { text: 'Pulling the latest…' }
  if (state?.problem) return { text: state.problem, warn: true }
  const parts: string[] = []
  if (repo.subject) parts.push(repo.subject)
  if (repo.changedFiles > 0) parts.push(`${repo.changedFiles} uncommitted file${repo.changedFiles === 1 ? '' : 's'}`)
  if (repo.behind) parts.push(`${repo.behind} behind`)
  return { text: parts.join(' · ') || (repo.commit ? repo.commit.slice(0, 10) : 'No commits yet') }
}

/**
 * The repositories of the workspace, to pick one or more for a session. Picking one pulls it;
 * its branch opens a second page with the branches, and picking a branch switches and pulls.
 * Typing a clone URL or owner/name offers to fetch it.
 */
export function RepoPicker({ workspace, picks, branchesOf = null }: Props) {
  const [query, setQuery] = useState('')
  const [page, setPage] = useState<string | null>(branchesOf)
  /** the form for a repository that is not in the workspace yet */
  const [adding, setAdding] = useState(false)
  const [reference, setReference] = useState('')
  const fieldId = useId()
  const picked = picks.picks.repos.map((repo) => repo.name)

  if (page) {
    const repo = workspace?.repos.find((candidate) => candidate.name === page)
    return (
      <Branches
        name={page}
        current={repo?.branch}
        onBack={() => setPage(null)}
        onPick={(branch) => {
          void picks.switchBranch(page, branch)
          setPage(null)
        }}
      />
    )
  }

  const typed = query.trim()
  const repos = workspace?.repos ?? []
  const matches = typed ? repos.filter((repo) => repo.name.toLowerCase().includes(typed.toLowerCase())) : repos
  const canAdd = typed.length > 0 && looksLikeARepository(typed) && !repos.some((repo) => repo.name === typed)
  const add = () => {
    if (!canAdd || picks.adding) return
    void picks.addRepo(typed).then((added) => added && setQuery(''))
  }

  return (
    <div>
      <MenuField
        autoFocus
        value={query}
        placeholder="Search, or paste a clone URL or owner/name"
        aria-label="Search repositories"
        onChange={(e) => {
          setQuery(e.target.value)
          picks.clearAddProblem()
        }}
        onKeyDown={(e) => {
          if (e.key !== 'Enter') return
          e.preventDefault()
          if (canAdd) add()
          else if (matches.length === 1) picks.toggleRepo(matches[0].name)
        }}
      />

      {!workspace ? (
        <p className="px-3.5 py-4 text-caption text-tertiary">Looking in the workspace…</p>
      ) : (
        <ul className="max-h-72 overflow-y-auto p-1.5" aria-label="Repositories">
          {matches.map((repo) => {
            const on = picked.includes(repo.name)
            const state = picks.states[repo.name]
            const { text, warn } = line(repo, state)
            return (
              <li key={repo.name} className="flex items-center gap-1 rounded-md pr-1.5 transition-colors hover:bg-surface-secondary">
                <button
                  type="button"
                  role="menuitemcheckbox"
                  aria-checked={on}
                  onClick={() => picks.toggleRepo(repo.name)}
                  className="flex min-w-0 flex-1 items-center gap-2.5 rounded-md px-2 py-2 text-left"
                >
                  <Tick on={on} />
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-sm font-medium text-primary">{repo.name}</span>
                    <span className={cx('block truncate text-caption2', warn ? 'text-warning' : 'text-tertiary')} title={text}>
                      {text}
                    </span>
                  </span>
                </button>
                {state?.busy ? (
                  <Spinner className="mx-2" />
                ) : (
                  <button
                    type="button"
                    onClick={() => setPage(repo.name)}
                    title={`Branches of ${repo.name}`}
                    className="flex max-w-[45%] shrink-0 items-center gap-1 rounded-full border border-stroke-light bg-surface px-2 py-1 font-mono text-caption2 text-secondary transition-colors hover:border-stroke hover:text-primary"
                  >
                    <Icon name="branch" size={11} className="shrink-0" />
                    <span className="truncate">{repo.branch ?? 'no branch'}</span>
                    <Icon name="chevron-down" size={10} className="shrink-0" />
                  </button>
                )}
              </li>
            )
          })}
          {matches.length === 0 && !canAdd && (
            <li className="px-2 py-3 text-caption text-tertiary">
              {repos.length === 0
                ? 'No repositories yet. Add one below and it is fetched for you.'
                : `Nothing here is called "${typed}". Add it below with its clone URL or owner/name.`}
            </li>
          )}
        </ul>
      )}

      {workspace?.gitAvailable !== false && (
        <div className="border-t border-stroke-light p-1.5">
          {picks.adding ? (
            <p className="flex items-start gap-2.5 px-2 py-2 text-sm text-primary">
              <Spinner size={16} className="mt-0.5" />
              <span className="min-w-0">
                <span className="block truncate">Fetching {picks.adding}…</span>
                <span className="block text-caption2 text-tertiary">A first clone can take a few minutes. It uses your own git login.</span>
              </span>
            </p>
          ) : canAdd ? (
            <button
              type="button"
              onClick={add}
              className="flex w-full items-center gap-2.5 rounded-md px-2 py-2 text-left text-sm text-accent transition-colors hover:bg-accent-tint"
            >
              <Icon name="plus" size={16} className="shrink-0" />
              <span className="min-w-0 truncate">Add {typed}</span>
            </button>
          ) : adding ? (
            <form
              className="space-y-2 p-2"
              onSubmit={(e) => {
                e.preventDefault()
                const wanted = reference.trim()
                if (!wanted) return
                void picks.addRepo(wanted).then((added) => {
                  if (!added) return
                  setReference('')
                  setAdding(false)
                })
              }}
            >
              <label htmlFor={fieldId} className="block text-caption font-medium text-primary">
                Add a repository
              </label>
              <div className="flex gap-2">
                <input
                  id={fieldId}
                  autoFocus
                  value={reference}
                  onChange={(e) => {
                    setReference(e.target.value)
                    picks.clearAddProblem()
                  }}
                  placeholder="Clone URL or owner/name"
                  autoComplete="off"
                  spellCheck={false}
                  className="min-w-0 flex-1 rounded-sm border border-stroke-light bg-surface px-2.5 py-1.5 font-mono text-caption text-primary placeholder:text-tertiary"
                />
                <Button type="submit" variant="primary" size="sm" disabled={!reference.trim()}>
                  Add
                </Button>
              </div>
              <p className="text-caption2 text-tertiary">
                It is cloned into <span className="break-all font-mono">{workspace?.directory ?? 'the workspace'}</span> with your own git login
                {workspace?.gitBase ? (
                  <>
                    . <span className="font-mono">owner/name</span> comes from <span className="break-all font-mono">{workspace.gitBase}</span>.
                  </>
                ) : (
                  '.'
                )}
              </p>
            </form>
          ) : (
            <button
              type="button"
              onClick={() => setAdding(true)}
              className="flex w-full items-center gap-2.5 rounded-md px-2 py-2 text-left text-sm text-accent transition-colors hover:bg-accent-tint"
            >
              <Icon name="plus" size={16} />
              Add repository
            </button>
          )}
        </div>
      )}
      {picks.addProblem && <p className="border-t border-stroke-light bg-critical-tint px-3.5 py-2.5 text-caption text-primary">{picks.addProblem}</p>}

      <MenuNote>
        {workspace?.gitAvailable === false
          ? (workspace.problem ?? 'git is not installed, so repositories cannot be fetched.')
          : 'A repository is pulled when you pick it, and again when you pick a branch.'}
      </MenuNote>
    </div>
  )
}

/** The second page: the branches of one repository, newest work first. */
function Branches({ name, current, onBack, onPick }: { name: string; current?: string; onBack: () => void; onPick: (branch: string) => void }) {
  const [found, setFound] = useState<RepoBranches | null>(null)
  const [problem, setProblem] = useState<string | null>(null)
  const [query, setQuery] = useState('')

  useEffect(() => {
    let live = true
    api
      .branches(name)
      .then((branches) => live && setFound(branches))
      .catch((failure: unknown) => live && setProblem(failure instanceof Error ? failure.message : String(failure)))
    return () => {
      live = false
    }
  }, [name])

  const typed = query.trim()
  const matches = (found?.branches ?? []).filter((branch) => branch.toLowerCase().includes(typed.toLowerCase()))
  // the list is cut at a few hundred, so a branch that is not shown can still be asked for by name
  const canAsk = !!found && typed.length > 0 && !found.branches.includes(typed) && found.total > found.branches.length

  return (
    <div>
      <div className="flex items-center gap-1 border-b border-stroke-light px-1.5 py-1.5">
        <button
          type="button"
          onClick={onBack}
          className="flex items-center gap-1.5 rounded-md px-2 py-1.5 text-sm font-medium text-primary transition-colors hover:bg-surface-secondary"
        >
          <Icon name="arrow-left" size={14} />
          <span className="truncate">{name}</span>
        </button>
        <span className="text-caption2 text-tertiary">branches</span>
      </div>
      <MenuField
        autoFocus
        value={query}
        placeholder="Search branches"
        aria-label={`Search the branches of ${name}`}
        onChange={(e) => setQuery(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === 'Escape' && typed === '') {
            e.stopPropagation()
            onBack()
          }
          if (e.key !== 'Enter') return
          e.preventDefault()
          if (matches.length === 1) onPick(matches[0])
          else if (matches.includes(typed) || canAsk) onPick(typed)
        }}
      />
      {problem ? (
        <p className="bg-critical-tint px-3.5 py-3 text-caption text-primary">{problem}</p>
      ) : !found ? (
        <p className="flex items-center gap-2 px-3.5 py-4 text-caption text-tertiary">
          <Spinner /> Asking the remote for its branches…
        </p>
      ) : (
        <ul className="max-h-72 overflow-y-auto p-1.5" aria-label={`Branches of ${name}`}>
          {matches.map((branch) => (
            <li key={branch}>
              <button
                type="button"
                onClick={() => onPick(branch)}
                className="flex w-full items-center gap-2.5 rounded-md px-2 py-1.5 text-left transition-colors hover:bg-surface-secondary"
              >
                <Icon name="check" size={14} strokeWidth={2.4} className={cx('shrink-0', branch === current ? 'text-accent' : 'text-transparent')} />
                <span className="min-w-0 truncate font-mono text-footnote text-primary">{branch}</span>
              </button>
            </li>
          ))}
          {canAsk && (
            <li>
              <button
                type="button"
                onClick={() => onPick(typed)}
                className="flex w-full items-center gap-2.5 rounded-md px-2 py-1.5 text-left text-sm text-accent transition-colors hover:bg-accent-tint"
              >
                <Icon name="plus" size={14} className="shrink-0" />
                <span className="min-w-0 truncate">
                  Use <span className="font-mono text-footnote">{typed}</span>
                </span>
              </button>
            </li>
          )}
          {matches.length === 0 && !canAsk && <li className="px-2 py-3 text-caption text-tertiary">No branch matches.</li>}
        </ul>
      )}
      <MenuNote>
        {found?.note ? `${found.note} ` : ''}
        {found && found.total > found.branches.length ? `Showing ${found.branches.length} of ${found.total}. Type a name to use another. ` : ''}
        Picking a branch switches to it and pulls the latest.
      </MenuNote>
    </div>
  )
}
