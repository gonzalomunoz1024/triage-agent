import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../lib/api'
import type { ClusterLogin, ClusterStatus, Picks, RepoResult, WorkspaceStatus } from '../types/triage'
import { useStored } from './useStored'

/** Where one picked repository stands with git, as far as the prompt box needs to say. */
export interface RepoState {
  /** git is at work on it now */
  busy?: 'pulling' | 'switching'
  /** the last pull or switch could not do all that was asked: why, in git's words */
  problem?: string
}

/** How the workspace starts a note about something git did not do, see WorkspaceUseCase on the backend. */
const TROUBLE = /^(Not |Could not )/

/**
 * What stands between a repository and being up to date, in git's words, or nothing. A fetch that
 * failed counts even though the repository can still be read: the person asked for the latest.
 */
function problemOf(result: RepoResult): string | undefined {
  const trouble = result.notes.filter((note) => TROUBLE.test(note))
  if (trouble.length > 0) return trouble.join(' ')
  return result.ok ? undefined : result.notes.join(' ') || 'git could not bring it up to date.'
}

/**
 * What tells one cluster from another across refreshes: its API URL. The context that stands for a
 * cluster can change when its logins are checked, so a pick is not kept by context name.
 */
export const clusterKey = (cluster: ClusterLogin): string => cluster.server ?? `context:${cluster.context}`

/**
 * What the person picked in the prompt box for their next session: repositories and clusters.
 * The picks are remembered in this browser, so tomorrow's session starts where today's did.
 *
 * Picking a repository pulls it, and so does picking one of its branches: a session never starts
 * on code that was only current the last time someone looked.
 */
export function usePicks(workspace: WorkspaceStatus | null, clusters: ClusterStatus | null, refreshWorkspace: () => Promise<void>) {
  const [repos, setRepos] = useStored<string[]>('triage-picked-repos', [])
  const [clusterKeys, setClusterKeys] = useStored<string[]>('triage-picked-clusters', [])
  const [states, setStates] = useState<Record<string, RepoState>>({})
  /** a repository being cloned or looked up by what was typed */
  const [adding, setAdding] = useState<string | null>(null)
  const [addProblem, setAddProblem] = useState<string | null>(null)
  // async work reads the newest picks, not the ones from the render that started it
  const latest = useRef({ repos, clusterKeys })
  latest.current = { repos, clusterKeys }

  // a pick that no longer exists (a folder removed, a login gone) is not sent; it comes back by itself if the thing does
  const pickedRepos = repos.filter((name) => workspace?.repos.some((repo) => repo.name === name))
  const pickedClusters = (clusters?.clusters ?? []).filter((cluster) => clusterKeys.includes(clusterKey(cluster)))

  /** the repositories git is working on for this page: one job each at a time, or they trip over each other's lock */
  const inFlight = useRef(new Set<string>())

  /** Fetches and fast-forwards one repository, on `branch` when one is named. */
  const bring = useCallback(
    async (name: string, branch?: string) => {
      if (inFlight.current.has(name)) return
      inFlight.current.add(name)
      setStates((all) => ({ ...all, [name]: { busy: branch ? 'switching' : 'pulling' } }))
      let problem: string | undefined
      try {
        problem = problemOf(await api.useRepo({ repo: name, branch, update: true }))
      } catch (failure) {
        problem = failure instanceof Error ? failure.message : String(failure)
      }
      await refreshWorkspace()
      inFlight.current.delete(name)
      setStates((all) => ({ ...all, [name]: { problem } }))
    },
    [refreshWorkspace],
  )

  // picks remembered from an earlier day are pulled once when the page opens
  const pulledAtStart = useRef(false)
  useEffect(() => {
    if (!workspace || pulledAtStart.current) return
    pulledAtStart.current = true
    for (const name of latest.current.repos) {
      if (workspace.repos.some((repo) => repo.name === name)) void bring(name)
    }
  }, [workspace, bring])

  const toggleRepo = useCallback(
    (name: string) => {
      const picked = latest.current.repos
      if (picked.includes(name)) {
        setRepos(picked.filter((item) => item !== name))
      } else {
        setRepos([...picked, name])
        void bring(name)
      }
    },
    [bring, setRepos],
  )

  /** Switches a repository to a branch and pulls it. A repository whose branch is chosen is picked too. */
  const switchBranch = useCallback(
    (name: string, branch: string) => {
      if (!latest.current.repos.includes(name)) setRepos([...latest.current.repos, name])
      return bring(name, branch)
    },
    [bring, setRepos],
  )

  /** Clones what was typed (a URL or owner/name), or reuses it when it is already there, and picks it. */
  const addRepo = useCallback(
    async (reference: string): Promise<boolean> => {
      setAdding(reference)
      setAddProblem(null)
      try {
        const result = await api.useRepo({ repo: reference, update: true })
        await refreshWorkspace()
        const name = result.repo.name
        if (!latest.current.repos.includes(name)) setRepos([...latest.current.repos, name])
        setStates((all) => ({ ...all, [name]: { problem: problemOf(result) } }))
        return true
      } catch (failure) {
        setAddProblem(failure instanceof Error ? failure.message : String(failure))
        return false
      } finally {
        setAdding(null)
      }
    },
    [refreshWorkspace, setRepos],
  )

  const toggleCluster = useCallback(
    (key: string) => {
      const picked = latest.current.clusterKeys
      setClusterKeys(picked.includes(key) ? picked.filter((item) => item !== key) : [...picked, key])
    },
    [setClusterKeys],
  )

  /** Picks a cluster, for one the person just signed in to. */
  const pickCluster = useCallback(
    (key: string) => {
      if (!latest.current.clusterKeys.includes(key)) setClusterKeys([...latest.current.clusterKeys, key])
    },
    [setClusterKeys],
  )

  /** The picks as a session keeps them: with the branch and the name the person saw. */
  const picks: Picks = {
    repos: pickedRepos.map((name) => ({ name, branch: workspace?.repos.find((repo) => repo.name === name)?.branch })),
    clusters: pickedClusters.map((cluster) => ({ context: cluster.context, name: cluster.name })),
  }

  return {
    picks,
    /** the keys of the picked clusters, see {@link clusterKey} */
    clusterKeys: pickedClusters.map(clusterKey),
    states,
    /** some picked repository is still being pulled, so a session started now would read half of it */
    busy: pickedRepos.some((name) => states[name]?.busy) || adding !== null,
    adding,
    addProblem,
    clearAddProblem: useCallback(() => setAddProblem(null), []),
    toggleRepo,
    switchBranch,
    addRepo,
    toggleCluster,
    pickCluster,
  }
}

export type PicksState = ReturnType<typeof usePicks>
