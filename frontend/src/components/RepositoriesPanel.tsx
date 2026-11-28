import { useState } from 'react'
import type { WorkspaceTask } from '../hooks/useWorkspace'
import type { Repo, RepoResult, WorkspaceStatus } from '../types/triage'
import { CopyIconButton } from './CopyButton'
import { Button } from './ui/Button'
import { Card } from './ui/Card'
import { StatusDot } from './ui/StatusDot'

const plural = (count: number, one: string, many: string) => `${count} ${count === 1 ? one : many}`

function facts(repo: Repo): string {
  const parts = [repo.branch ?? 'no branch']
  if (repo.commit) parts.push(repo.commit)
  if (repo.changedFiles > 0) parts.push(plural(repo.changedFiles, 'uncommitted change', 'uncommitted changes'))
  if (repo.behind && repo.behind > 0) parts.push(`${repo.behind} behind`)
  if (repo.ahead && repo.ahead > 0) parts.push(`${repo.ahead} ahead`)
  return parts.join(' · ')
}

function Row({ repo, updating, disabled, onUpdate }: { repo: Repo; updating: boolean; disabled: boolean; onUpdate: () => void }) {
  const behind = (repo.behind ?? 0) > 0
  return (
    <li className="py-2">
      <div className="flex items-start gap-2">
        <StatusDot kind={repo.changedFiles > 0 || behind ? 'warning' : 'ok'} pulse={updating} className="mt-1.5" />
        <div className="min-w-0 flex-1">
          <div className="break-all font-mono text-caption text-primary" title={repo.origin ?? repo.path}>
            {repo.name}
          </div>
          <div className="text-caption2 text-tertiary" title={repo.subject}>
            {updating ? 'Updating…' : facts(repo)}
          </div>
        </div>
        {repo.origin && (
          <button
            onClick={onUpdate}
            disabled={disabled}
            className="shrink-0 text-caption2 text-tertiary underline-offset-2 hover:text-primary hover:underline disabled:opacity-50"
          >
            Update
          </button>
        )}
      </div>
    </li>
  )
}

interface Props {
  workspace: WorkspaceStatus | null
  task: WorkspaceTask | null
  error: string | null
  last: RepoResult | null
  onAdd: (repo: string) => Promise<boolean>
  onUpdate: (name: string) => void
  onRefresh: () => void
  /** the person started typing again, so the last message has been read */
  onDismiss: () => void
}

/**
 * The folder the app keeps repositories in. A repository named in a prompt is cloned here the
 * first time and found here every time after; shell commands start in this folder.
 */
export function RepositoriesPanel({ workspace, task, error, last, onAdd, onUpdate, onRefresh, onDismiss }: Props) {
  const [repo, setRepo] = useState('')
  const busy = task !== null
  const canAdd = !busy && repo.trim().length > 0 && !!workspace?.gitAvailable

  const add = async () => {
    if (!canAdd) return
    if (await onAdd(repo.trim())) setRepo('')
  }

  return (
    <Card
      title="Repositories"
      action={
        workspace && (
          <button
            onClick={onRefresh}
            disabled={busy}
            className="text-caption text-tertiary underline-offset-2 hover:text-primary hover:underline disabled:opacity-50"
          >
            Refresh
          </button>
        )
      }
    >
      {!workspace ? (
        <p className="text-caption text-tertiary">Looking for git…</p>
      ) : (
        <>
          {workspace.problem && <p className="mb-3 text-caption text-primary">{workspace.problem}</p>}
          {workspace.repos.length > 0 ? (
            <ul className="-my-2 divide-y divide-stroke-light">
              {workspace.repos.map((item) => (
                <Row
                  key={item.name}
                  repo={item}
                  updating={task?.kind === 'update' && task.target === item.name}
                  disabled={busy}
                  onUpdate={() => onUpdate(item.name)}
                />
              ))}
            </ul>
          ) : (
            !workspace.problem && (
              <p className="text-caption text-tertiary">
                No repositories yet. Add one here, or name one in a prompt and it is cloned for you.
              </p>
            )
          )}

          <form
            className="mt-4 flex items-center gap-2"
            onSubmit={(event) => {
              event.preventDefault()
              void add()
            }}
          >
            <label htmlFor="add-repo" className="sr-only">
              Repository to add
            </label>
            <input
              id="add-repo"
              value={repo}
              onChange={(event) => {
                setRepo(event.target.value)
                if (error || last) onDismiss()
              }}
              disabled={busy || !workspace.gitAvailable}
              placeholder="Clone URL or owner/name"
              autoComplete="off"
              spellCheck={false}
              className="no-focus-ring min-w-0 flex-1 rounded-sm border border-stroke-light bg-surface-tertiary px-2 py-1.5 font-mono text-caption text-primary outline-none placeholder:font-sans placeholder:text-tertiary focus:border-accent disabled:opacity-60"
            />
            <Button type="submit" size="sm" disabled={!canAdd}>
              Add
            </Button>
          </form>

          {task?.kind === 'add' && (
            <p className="mt-3 text-caption text-secondary" aria-live="polite">
              Getting <span className="break-all font-mono">{task.target}</span>… A first clone can take a few minutes.
            </p>
          )}
          {error && (
            <p className="mt-3 break-words rounded-md bg-critical-tint p-3 text-caption text-primary" role="alert">
              {error}
            </p>
          )}
          {last && !error && !busy && (
            <p className={`mt-3 break-words rounded-md p-3 text-caption text-primary ${last.ok ? 'bg-surface-secondary' : 'bg-warning-tint'}`}>
              <span className="font-mono">{last.repo.name}</span>: {last.notes.join(' ')}
            </p>
          )}

          <div className="mt-4 border-t border-stroke-light pt-3 text-caption2 text-tertiary">
            <div className="flex items-start gap-1">
              <p className="min-w-0 flex-1">
                Kept in <code className="break-all font-mono text-secondary">{workspace.directory}</code>
              </p>
              <CopyIconButton text={workspace.directory} label="Copy folder path" />
            </div>
            <p>
              Shell commands start in this folder. <span className="font-mono">owner/name</span> is cloned from{' '}
              <span className="break-all font-mono">{workspace.gitBase}</span>
              {workspace.gitVersion ? `, with git ${workspace.gitVersion} and your own git login.` : '.'}
            </p>
          </div>
        </>
      )}
    </Card>
  )
}
