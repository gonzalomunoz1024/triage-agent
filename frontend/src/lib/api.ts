import { whole } from './runs'
import { wholePlan, wholeStep } from './pullRequest'
import { wholeChanges } from './work'
import type { WorkspaceChanges } from '../types/changes'
import type { CommitRequest, PullRequestPlan, PullRequestStep } from '../types/pullRequest'
import type {
  BridgeStatus,
  ClusterStatus,
  LoginResult,
  PromptAccepted,
  PromptEvent,
  PromptRequest,
  Project,
  ProjectDraft,
  ProjectList,
  RepoBranches,
  SessionDetail,
  SessionList,
  RepoResult,
  Skills,
  Toolset,
  WorkspaceStatus,
} from '../types/triage'

async function json<T>(res: Response): Promise<T> {
  if (!res.ok) {
    // the backend answers errors as {"error": "..."}; fall back to the status line
    let message = `${res.status} ${res.statusText}`
    try {
      const body = (await res.json()) as { error?: string }
      if (body.error) message = body.error
    } catch {
      /* not JSON */
    }
    throw new Error(message)
  }
  return (await res.json()) as T
}

export const api = {
  status: (): Promise<BridgeStatus> =>
    fetch('/v1/bridge/status', { headers: { Accept: 'application/json' } }).then((res) => json<BridgeStatus>(res)),

  /** Asks the agents for their state again; the next status carries what they say. */
  refreshAgents: (): Promise<unknown> => fetch('/v1/agents/refresh', { method: 'POST' }),

  toolsets: (): Promise<Toolset[]> =>
    fetch('/v1/toolsets', { headers: { Accept: 'application/json' } }).then((res) => json<Toolset[]>(res)),

  /** `check` also asks each cluster whether the login still works, which takes a few seconds. */
  clusters: (check: boolean): Promise<ClusterStatus> =>
    fetch(`/v1/clusters?check=${check}`, { headers: { Accept: 'application/json' } }).then((res) => json<ClusterStatus>(res)),

  /**
   * Signs in to a cluster with oc: through the browser for an API URL, or by running the line from
   * the web console's "Copy login command". Answers when oc is done, which can take minutes.
   */
  login: (request: { server: string } | { command: string }): Promise<LoginResult> =>
    fetch('/v1/clusters/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(request),
    }).then((res) => json<LoginResult>(res)),

  workspace: (): Promise<WorkspaceStatus> =>
    fetch('/v1/workspace', { headers: { Accept: 'application/json' } }).then((res) => json<WorkspaceStatus>(res)),

  /** Clones the repository into the workspace, or reuses it. A first clone can take minutes. */
  useRepo: (request: { repo: string; branch?: string; update?: boolean }): Promise<RepoResult> =>
    fetch('/v1/workspace/repos', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(request),
    }).then((res) => json<RepoResult>(res)),

  /** The branches of one repository in the workspace. The server fetches first when its last fetch is old. */
  branches: (name: string): Promise<RepoBranches> =>
    fetch(`/v1/workspace/repos/${encodeURIComponent(name)}/branches`, { headers: { Accept: 'application/json' } }).then((res) =>
      json<RepoBranches>(res),
    ),

  /**
   * What is uncommitted in these repositories of the workspace right now.
   *
   * @param repos the repositories' folder names
   * @param diffs also the changes themselves; without them only which files changed and by how much
   */
  changes: (repos: string[], diffs: boolean): Promise<WorkspaceChanges> => {
    const query = new URLSearchParams(repos.map((repo) => ['repo', repo]))
    query.set('diffs', String(diffs))
    return fetch(`/v1/workspace/changes?${query}`, { headers: { Accept: 'application/json' } })
      .then((res) => json<unknown>(res))
      .then(wholeChanges)
  },

  /** Where one repository of the workspace stands on the way to a pull request. */
  pullRequest: (name: string): Promise<PullRequestPlan> =>
    fetch(`/v1/workspace/repos/${encodeURIComponent(name)}/pull-request`, { headers: { Accept: 'application/json' } })
      .then((res) => json<unknown>(res))
      .then((raw) => wholePlan(raw, name)),

  /**
   * Commits changed files of a repository onto a branch of its own, made now when it is new. With
   * no files it moves commits the agent made onto that branch. Nothing leaves this machine.
   */
  commitChanges: (name: string, request: CommitRequest): Promise<PullRequestStep> =>
    fetch(`/v1/workspace/repos/${encodeURIComponent(name)}/commit`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(request),
    })
      .then((res) => json<unknown>(res))
      .then((raw) => wholeStep(raw, name)),

  /** Pushes the repository's own branch with the person's git login. A push over a VPN can take minutes. */
  pushBranch: (name: string): Promise<PullRequestStep> =>
    fetch(`/v1/workspace/repos/${encodeURIComponent(name)}/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: '{}',
    })
      .then((res) => json<unknown>(res))
      .then((raw) => wholeStep(raw, name)),

  /** The saved projects, by name. */
  projects: (): Promise<ProjectList> =>
    fetch('/v1/projects', { headers: { Accept: 'application/json' } }).then((res) => json<ProjectList>(res)),

  /** Saves a new project, or with `id` replaces what an existing one holds. */
  saveProject: (draft: ProjectDraft, id?: string): Promise<Project> =>
    fetch(id ? `/v1/projects/${encodeURIComponent(id)}` : '/v1/projects', {
      method: id ? 'PUT' : 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(draft),
    }).then((res) => json<Project>(res)),

  deleteProject: async (id: string): Promise<void> => {
    const res = await fetch(`/v1/projects/${encodeURIComponent(id)}`, { method: 'DELETE' })
    if (!res.ok && res.status !== 404) await json<unknown>(res)
  },

  /** The skills that can be attached to a message, read from disk now. */
  skills: (): Promise<Skills> => fetch('/v1/skills', { headers: { Accept: 'application/json' } }).then((res) => json<Skills>(res)),

  /** Starts a session, or with `conversation` set says the next thing in one. */
  submit: (request: PromptRequest): Promise<PromptAccepted> =>
    fetch('/v1/prompts', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(request),
    }).then((res) => json<PromptAccepted>(res)),

  /**
   * Where the page gets a picture the app saved with a prompt.
   *
   * @param path the picture's path from the triage folder down, as the app gave it: `uploads/login-error.png`
   */
  uploadUrl: (path: string): string =>
    `/v1/workspace/uploads/${path
      .replace(/^uploads\//, '')
      .split('/')
      .map(encodeURIComponent)
      .join('/')}`,

  cancel: (id: string): Promise<unknown> => fetch(`/v1/prompts/${encodeURIComponent(id)}/cancel`, { method: 'POST' }),

  /** The sessions the app keeps, newest first: the ones from before a restart too. */
  sessions: (): Promise<SessionList> => fetch('/v1/sessions', { headers: { Accept: 'application/json' } }).then((res) => json<SessionList>(res)),

  /** Everything said in one kept session. */
  session: (id: string): Promise<SessionDetail> =>
    fetch(`/v1/sessions/${encodeURIComponent(id)}`, { headers: { Accept: 'application/json' } }).then((res) => json<SessionDetail>(res)),

  /** Removes a session for good. One that is gone already counts as removed. */
  forget: async (id: string): Promise<void> => {
    const res = await fetch(`/v1/sessions/${encodeURIComponent(id)}`, { method: 'DELETE', headers: { Accept: 'application/json' } })
    if (res.ok || res.status === 404) return
    let message = `${res.status} ${res.statusText}`
    try {
      const body = (await res.json()) as { error?: string }
      if (body.error) message = body.error
    } catch {
      /* not JSON */
    }
    throw new Error(message)
  },

  /** Answers "may this tool call run?" for one call of a running prompt. */
  decide: (id: string, callId: string, approve: boolean): Promise<void> =>
    fetch(`/v1/prompts/${encodeURIComponent(id)}/approvals/${encodeURIComponent(callId)}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ approve }),
    }).then((res) => {
      if (!res.ok && res.status !== 404) throw new Error(`${res.status} ${res.statusText}`)
    }),

  /** Answers a question the model asked through ask_user in a running prompt. */
  answer: (id: string, callId: string, answer: string): Promise<void> =>
    fetch(`/v1/prompts/${encodeURIComponent(id)}/answers/${encodeURIComponent(callId)}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ answer }),
    }).then((res) => {
      if (!res.ok && res.status !== 404) throw new Error(`${res.status} ${res.statusText}`)
    }),

  /**
   * Follows one prompt over /ws/prompts/{id}. The server replays the run from its first event and
   * closes the socket after the final one. Returns a function that stops following.
   */
  follow(id: string, onEvent: (event: PromptEvent) => void, onClose: () => void): () => void {
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    const socket = new WebSocket(`${scheme}://${window.location.host}/ws/prompts/${encodeURIComponent(id)}`)
    socket.onmessage = (message) => {
      try {
        onEvent(whole(JSON.parse(String(message.data)) as PromptEvent))
      } catch {
        /* ignore a malformed frame */
      }
    }
    socket.onclose = onClose
    return () => {
      socket.onclose = null
      socket.close()
    }
  },
}
