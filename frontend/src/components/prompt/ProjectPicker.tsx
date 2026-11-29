import { useRef, useState } from 'react'
import { cx } from '../../lib/cx'
import type { ProjectsState } from '../../hooks/useProjects'
import type { Project, ProjectCluster, ProjectDraft } from '../../types/triage'
import { Button } from '../ui/Button'
import { Icon } from '../ui/Icons'
import { MenuField, MenuNote, Spinner, Tick } from './parts'

/** What a saved file of projects looks like, so a teammate can import the same set. */
const EXPORT_KIND = 'triage-agent/projects'

const plural = (count: number, word: string) => `${count} ${word}${count === 1 ? '' : 's'}`

/** Tells one cluster from another the same way the prompt box does: by API URL, else by context. */
export const projectClusterKey = (cluster: ProjectCluster) => cluster.server ?? `context:${cluster.context}`

/** Whether the box holds exactly what the project holds. Order does not count. */
export function holdsProject(project: Project, draft: ProjectDraft): boolean {
  const same = (a: string[], b: string[]) => a.length === b.length && [...a].sort().join('\n') === [...b].sort().join('\n')
  return (
    same(
      project.repos.map((repo) => `${repo.name}@${repo.branch ?? ''}`),
      draft.repos.map((repo) => `${repo.name}@${repo.branch ?? ''}`),
    ) &&
    same(project.clusters.map(projectClusterKey), draft.clusters.map(projectClusterKey)) &&
    same(project.skills, draft.skills) &&
    (project.agent ?? '') === (draft.agent ?? '')
  )
}

/** One line on what a project holds, for the list. */
function summary(project: ProjectDraft, agentName: (id: string) => string | undefined): string {
  const parts = [plural(project.repos.length, 'repository').replace('repositorys', 'repositories')]
  if (project.clusters.length > 0) parts.push(plural(project.clusters.length, 'cluster'))
  if (project.skills.length > 0) parts.push(plural(project.skills.length, 'skill'))
  const agent = project.agent && agentName(project.agent)
  if (agent) parts.push(agent)
  return parts.join(' · ')
}

interface Props {
  projects: ProjectsState
  /** what the box holds now, as a project would save it; null when nothing is picked */
  current: ProjectDraft | null
  agentName: (id: string) => string | undefined
  onLoad: (project: Project) => void
}

/**
 * The saved projects, to load one into the box in a click, and the place to save what is picked
 * as a new project or over the one that was loaded. A project is a set of repositories with their
 * branches, clusters, skills and the agent, so ten repositories are picked once, not every day.
 */
export function ProjectPicker({ projects, current, agentName, onLoad }: Props) {
  const [query, setQuery] = useState('')
  /** the name being typed for a new project; null while the form is closed */
  const [naming, setNaming] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const [note, setNote] = useState<string | null>(null)
  /** the project whose delete waits for a second click */
  const [deleting, setDeleting] = useState<string | null>(null)
  const importer = useRef<HTMLInputElement>(null)

  const list = projects.projects
  const active = projects.active
  const typed = query.trim().toLowerCase()
  const shown = (list ?? []).filter(
    (project) =>
      !typed || project.name.toLowerCase().includes(typed) || project.repos.some((repo) => repo.name.toLowerCase().includes(typed)),
  )
  const changed = !!active && !!current && !holdsProject(active, current)

  const run = async (work: () => Promise<unknown>) => {
    setSaving(true)
    setProblem(null)
    setNote(null)
    try {
      await work()
      return true
    } catch (failure) {
      setProblem(failure instanceof Error ? failure.message : String(failure))
      return false
    } finally {
      setSaving(false)
    }
  }

  const saveNew = async () => {
    const name = naming?.trim()
    if (!current || !name) return
    if (await run(() => projects.save({ ...current, name }))) {
      setNaming(null)
      setNote(`Saved as “${name}”.`)
    }
  }

  const exportAll = () => {
    const body = JSON.stringify({ kind: EXPORT_KIND, version: 1, projects: (list ?? []).map(({ id: _id, createdAt: _c, updatedAt: _u, ...draft }) => draft) }, null, 2)
    const link = document.createElement('a')
    link.href = URL.createObjectURL(new Blob([body], { type: 'application/json' }))
    link.download = 'triage-projects.json'
    link.click()
    URL.revokeObjectURL(link.href)
  }

  const importFile = async (file: File) => {
    await run(async () => {
      const parsed = JSON.parse(await file.text()) as { kind?: string; projects?: ProjectDraft[] }
      if (parsed.kind !== EXPORT_KIND || !Array.isArray(parsed.projects)) {
        throw new Error('That file is not a list of projects exported from Triage Agent.')
      }
      let count = 0
      for (const draft of parsed.projects) {
        // a project with the same name is brought up to date rather than doubled
        const same = (projects.projects ?? []).find((project) => project.name.toLowerCase() === draft.name?.trim().toLowerCase())
        await projects.save(
          { name: draft.name, repos: draft.repos ?? [], clusters: draft.clusters ?? [], skills: draft.skills ?? [], agent: draft.agent },
          same?.id,
        )
        count++
      }
      setNote(`Imported ${plural(count, 'project')}.`)
    })
  }

  return (
    <div>
      {(list?.length ?? 0) > 4 && (
        <MenuField autoFocus value={query} placeholder="Search projects or repositories" aria-label="Search projects" onChange={(e) => setQuery(e.target.value)} />
      )}

      {list === null ? (
        <p className="px-3.5 py-4 text-caption text-tertiary">{projects.loadProblem ?? 'Reading the saved projects…'}</p>
      ) : list.length === 0 ? (
        <p className="px-3.5 py-4 text-caption text-secondary">
          No projects yet. Pick repositories, clusters and skills, then save them here: the next session starts with all of them in one click.
        </p>
      ) : (
        <ul className="max-h-72 overflow-y-auto p-1.5" aria-label="Projects">
          {shown.map((project) =>
            deleting === project.id ? (
              <li key={project.id} className="flex items-center gap-2 rounded-md bg-surface-secondary px-2.5 py-2">
                <span className="min-w-0 flex-1 text-caption text-primary">
                  Delete <span className="font-medium">{project.name}</span>? Its repositories stay in the workspace.
                </span>
                <Button size="sm" variant="capsule" onClick={() => setDeleting(null)}>
                  Keep
                </Button>
                <Button
                  size="sm"
                  variant="warning-outline"
                  onClick={() => void run(() => projects.remove(project.id)).then(() => setDeleting(null))}
                >
                  Delete
                </Button>
              </li>
            ) : (
              <li key={project.id} className="group flex items-center gap-1 rounded-md pr-1.5 transition-colors hover:bg-surface-secondary">
                <button
                  type="button"
                  role="menuitemradio"
                  aria-checked={active?.id === project.id}
                  onClick={() => onLoad(project)}
                  title={`Load ${project.name}: ${project.repos.map((repo) => repo.name).join(', ')}`}
                  className="flex min-w-0 flex-1 items-center gap-2.5 rounded-md px-2 py-2 text-left"
                >
                  <Tick on={active?.id === project.id} />
                  <span className="min-w-0 flex-1">
                    <span className="block truncate text-sm font-medium text-primary">{project.name}</span>
                    <span className="block truncate text-caption2 text-tertiary">{summary(project, agentName)}</span>
                  </span>
                </button>
                <button
                  type="button"
                  onClick={() => setDeleting(project.id)}
                  aria-label={`Delete ${project.name}`}
                  title="Delete this project"
                  className="flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-tertiary opacity-0 transition-opacity hover:bg-stroke-light hover:text-primary focus:opacity-100 group-hover:opacity-100"
                >
                  <Icon name="close" size={12} />
                </button>
              </li>
            ),
          )}
          {shown.length === 0 && <li className="px-2.5 py-2 text-caption text-tertiary">No project matches.</li>}
        </ul>
      )}

      <div className="border-t border-stroke-light px-3.5 py-3">
        {naming !== null ? (
          <form
            className="flex items-center gap-2"
            onSubmit={(event) => {
              event.preventDefault()
              void saveNew()
            }}
          >
            <input
              autoFocus
              value={naming}
              maxLength={80}
              onChange={(event) => setNaming(event.target.value)}
              onKeyDown={(event) => {
                if (event.key === 'Escape') {
                  // closes the form, not the whole menu
                  event.preventDefault()
                  setNaming(null)
                }
              }}
              placeholder="Name, such as Payments"
              aria-label="Project name"
              className="h-8 min-w-0 flex-1 rounded-md border border-stroke-light bg-surface px-2.5 text-sm text-primary outline-none placeholder:text-tertiary focus:border-accent"
            />
            <Button type="submit" size="sm" variant="primary" disabled={saving || !naming.trim()}>
              {saving ? <Spinner size={12} /> : 'Save'}
            </Button>
          </form>
        ) : !current ? (
          <p className="text-caption text-tertiary">Pick repositories or clusters first, then save them as a project.</p>
        ) : (
          <div className="flex flex-wrap items-center gap-2">
            {active && changed && (
              <Button
                size="sm"
                variant="primary"
                disabled={saving}
                onClick={() => void run(() => projects.save({ ...current, name: active.name }, active.id)).then((ok) => ok && setNote(`Updated “${active.name}”.`))}
              >
                Update “{active.name}”
              </Button>
            )}
            {active && !changed ? (
              <p className="flex items-center gap-1.5 text-caption text-secondary">
                <Icon name="check" size={12} className="text-accent" /> The box holds “{active.name}” as saved.
              </p>
            ) : (
              <Button size="sm" variant={active ? 'capsule' : 'primary'} onClick={() => setNaming('')}>
                <Icon name="plus" size={12} /> {active ? 'Save as a new project' : 'Save these picks as a project'}
              </Button>
            )}
            {!active || changed ? (
              <span className="w-full text-caption2 text-tertiary">{summary(current, agentName)}</span>
            ) : null}
          </div>
        )}
        {(problem || note) && (
          <p role={problem ? 'alert' : 'status'} className={cx('mt-2 text-caption', problem ? 'text-warning' : 'text-secondary')}>
            {problem ?? note}
          </p>
        )}
      </div>

      <MenuNote className="flex items-center gap-3">
        <span className="min-w-0 flex-1 truncate" title={projects.place}>
          {projects.place ? `Kept on this Mac in ${projects.place}` : 'Kept on this Mac'}
        </span>
        {(list?.length ?? 0) > 0 && (
          <button type="button" onClick={exportAll} className="shrink-0 font-medium text-accent hover:underline">
            Export
          </button>
        )}
        <button type="button" onClick={() => importer.current?.click()} className="shrink-0 font-medium text-accent hover:underline">
          Import
        </button>
        <input
          ref={importer}
          type="file"
          accept="application/json,.json"
          className="sr-only"
          aria-label="Import projects"
          onChange={(event) => {
            const file = event.target.files?.[0]
            if (file) void importFile(file)
            event.target.value = ''
          }}
        />
      </MenuNote>
    </div>
  )
}
