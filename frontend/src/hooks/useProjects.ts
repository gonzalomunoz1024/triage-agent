import { useCallback, useEffect, useState } from 'react'
import { api } from '../lib/api'
import type { Project, ProjectDraft } from '../types/triage'
import { useStored } from './useStored'

/**
 * The saved projects: named sets of repositories, clusters and skills, kept by the app on this Mac.
 * The one loaded last is remembered in this browser, so the box can say which project it holds.
 */
export function useProjects(backendReachable: boolean) {
  const [projects, setProjects] = useState<Project[] | null>(null)
  const [place, setPlace] = useState<string | undefined>()
  const [loadProblem, setLoadProblem] = useState<string | null>(null)
  const [activeId, setActiveId] = useStored<string | null>('triage-active-project', null)

  const refresh = useCallback(async () => {
    try {
      const list = await api.projects()
      setProjects(list.projects)
      setPlace(list.place)
      setLoadProblem(null)
    } catch (failure) {
      setLoadProblem(failure instanceof Error ? failure.message : String(failure))
    }
  }, [])

  useEffect(() => {
    if (backendReachable) void refresh()
  }, [backendReachable, refresh])

  /** Saves the draft as a new project, or over `id`. Throws the app's refusal in words. */
  const save = useCallback(
    async (draft: ProjectDraft, id?: string): Promise<Project> => {
      const saved = await api.saveProject(draft, id)
      setProjects((all) =>
        [...(all ?? []).filter((project) => project.id !== saved.id), saved].sort((a, b) =>
          a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }),
        ),
      )
      setActiveId(saved.id)
      return saved
    },
    [setActiveId],
  )

  const remove = useCallback(
    async (id: string) => {
      await api.deleteProject(id)
      setProjects((all) => (all ?? []).filter((project) => project.id !== id))
      if (activeId === id) setActiveId(null)
    },
    [activeId, setActiveId],
  )

  const active = projects?.find((project) => project.id === activeId) ?? null

  return {
    projects,
    place,
    loadProblem,
    active,
    /** marks a project as the one the box holds; null when the person cleared the picks or chose by hand */
    setActive: setActiveId,
    refresh,
    save,
    remove,
  }
}

export type ProjectsState = ReturnType<typeof useProjects>
