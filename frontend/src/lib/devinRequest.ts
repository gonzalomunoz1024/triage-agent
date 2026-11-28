import type { DevinOptions } from '../hooks/useDevinOptions'
import type { DevinTriageRequest, Guidance, ImageInput, RepoRole, RepoTarget } from '../types/devin'
import type { Picks, Repo, WorkspaceStatus } from '../types/triage'

/** Devin's session modes. Which ones an organization has depends on its plan; the default always works. */
export const DEVIN_MODES = ['normal', 'fast', 'lite', 'ultra']

/** owner/name from where a workspace repository was cloned from. Devin and GitHub know it by that. */
export function repoReference(origin: string | undefined, name: string): string | undefined {
  if (!origin) return undefined
  const path = origin
    .replace(/\.git$/, '')
    .replace(/^[a-z+]+:\/\/[^/]+\//i, '')
    .replace(/^[^@/]+@[^:]+:/, '')
  // the last two parts: a server may put a group in front of the owner
  const parts = path.split('/').filter(Boolean)
  const reference = parts.slice(-2).join('/')
  return /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(reference) ? reference : undefined
}

/** A deploy repository holds the chart and each environment's values; by convention its name ends in -cd. */
export const roleOf = (name: string): RepoRole => (/-cd$/i.test(name) ? 'DEPLOY' : 'CODE')

/** Whether Devin clones a repository itself: what the person chose, else code yes and deploy no. */
export function devinClones(repo: Repo | undefined, name: string, options: DevinOptions): boolean {
  // a repository with no server Devin could know cannot be cloned by it, whatever was ticked
  if (!repo || !repoReference(repo.origin, name)) return false
  return options.synced[name] ?? roleOf(name) === 'CODE'
}

interface Asked {
  prompt: string
  images: ImageInput[]
  /** the Devin mode picked where another agent's model is picked; absent for the default */
  mode?: string
  skills: Guidance[]
}

/**
 * What the prompt box holds, as a request to start a session with Devin: the same repositories and
 * the same cluster another agent would get, plus where the app collects evidence for it.
 */
export function devinRequest(asked: Asked, picks: Picks, workspace: WorkspaceStatus | null, options: DevinOptions): DevinTriageRequest {
  const repos: RepoTarget[] = picks.repos.map((pick) => {
    const repo = workspace?.repos.find((candidate) => candidate.name === pick.name)
    const access = devinClones(repo, pick.name, options)
    return {
      repo: repoReference(repo?.origin, pick.name) ?? `local/${pick.name}`,
      branch: pick.branch,
      role: roleOf(pick.name),
      devinHasAccess: access,
      // the workspace copy is on the picked branch and was pulled when it was picked
      localPath: access ? undefined : repo?.path,
    }
  })
  const namespace = options.namespace.trim()
  const fromEnvironment = !!options.environment && !!options.environmentContext
  const context = (fromEnvironment ? options.environmentContext : undefined) ?? picks.clusters[0]?.context
  const cap = Number.parseInt(options.maxAcuLimit, 10)
  return {
    issue: asked.prompt,
    images: asked.images,
    repos,
    cluster: namespace
      ? {
          context,
          namespace,
          workload: options.workload.trim() || undefined,
          since: options.since || undefined,
          environment: options.environment || undefined,
          valuesFile: options.environment ? options.valuesFile || undefined : undefined,
        }
      : {},
    playbook: {
      mode: options.playbookMode,
      playbookId: options.playbookMode === 'EXISTING' ? options.playbookId.trim() || undefined : undefined,
    },
    maxAcuLimit: Number.isFinite(cap) && cap > 0 ? cap : undefined,
    reviewBeforeSending: options.review,
    autoCollect: options.autoCollect && !!namespace,
    mode: asked.mode,
    skills: asked.skills,
  }
}

/** Why the box cannot start a session with Devin yet, in a sentence the person can act on; nothing when it can. */
export function devinProblem(picks: Picks, options: DevinOptions): string | undefined {
  if (picks.repos.length === 0 && !options.namespace.trim()) return 'Pick a repository, or name a namespace under Options, so Devin has something to work from.'
  if (options.playbookMode === 'EXISTING' && !options.playbookId.trim()) return 'Choose which of your playbooks to use under Options, or switch to a generated one.'
  return undefined
}

/** What was asked before, put back as a prompt for a new session. */
export const issueOf = (request: DevinTriageRequest): string => request.issue
