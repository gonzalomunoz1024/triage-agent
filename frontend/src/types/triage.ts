/** Mirrors the backend's bridge slice (com.triage.agent.bridge.domain). */

export interface ModelInfo {
  id: string
  name: string
  vendor: string
  family: string
  version: string
  /** 0 when the agent does not say */
  maxInputTokens: number
}

/** One AI agent a prompt can be sent to, and where it stands right now. */
export interface AgentInfo {
  /** sent with a prompt: copilot, claude */
  id: string
  label: string
  /** a prompt can be sent to it now */
  available: boolean
  /** when it is not available: one sentence the person can act on */
  problem?: string | null
  /** with none picked the agent decides */
  models: ModelInfo[]
  /** versions and paths reported by the agent's host, for diagnosis */
  details: Record<string, unknown>
  /** it is handed a session's earlier messages with each prompt, rather than keeping its own or reading them as text */
  history?: boolean
}

export interface BridgeStatus {
  connected: boolean
  /** VS Code windows connected; each runs its own copy of the extension */
  windows: number
  connectedSince?: string
  /** true when the fake bridge is connected instead of VS Code */
  testMode: boolean
  environment: Record<string, unknown>
  /** every agent, listed even when VS Code is not connected */
  agents: AgentInfo[]
  pairingTokenFile: string
}

/** A picture as it is sent with a prompt. */
export interface ImageUpload {
  /** what the file was called where the person had it */
  name: string
  /** `data:image/png;base64,...` */
  dataUrl: string
}

/** A picture that came with a prompt, as the app keeps it: a file in the triage folder. */
export interface SavedImage {
  /** what the person's file was called */
  name: string
  /** where it is now, from the triage folder down: `uploads/login-error.png`. The person and the agent call it by this. */
  path: string
  mimeType: string
  bytes: number
}

/** A picture under the person's message. */
export interface RunImage {
  name: string
  /** what the page shows: the picture as it was sent, or the saved file for a session read back */
  src: string
  /** where the app saved it; absent until the app has answered */
  path?: string
  /** the name of a picture that has no path in the triage folder: the one it went to Devin under */
  caption?: string
}

export interface PromptRequest {
  prompt: string
  /** id of the agent to send it to; left out for the first one listed */
  agent?: string
  modelId?: string
  structured: boolean
  /** id of the toolset the model may call: 'all' for every tool; left out for none */
  toolset?: string
  /** approve tool calls without asking, except the ones that always ask */
  autoRun?: boolean
  /** names of the tools to offer from a toolset with choices; left out for its defaults (for 'all': everything) */
  tools?: string[]
  /** the session to carry on, from the answer to an earlier prompt; left out to start one */
  conversation?: string
  /** folder names of the workspace repositories picked for the session; left out to keep what it has */
  repos?: string[]
  /** context names of the clusters picked for the session; left out to keep what it has */
  clusters?: string[]
  /** ids of the skills attached to this one message */
  skills?: string[]
  /** pictures attached to this one message: at most 10, each at most 10 MB */
  images?: ImageUpload[]
}

/** Returned when a prompt is accepted. */
export interface PromptAccepted {
  /** follow the answer at /ws/prompts/{id} */
  id: string
  /** the session it belongs to; sent with the next prompt to carry on */
  conversation: string
  /** the pictures that came with it, as they were saved, in the order they were sent */
  images?: SavedImage[]
}

/** Where the cause of a problem is. */
export interface FindingLocation {
  /** path that starts with the repository's folder */
  file: string
  line?: number | null
  note?: string | null
}

/** What the model concluded, as it reported it through report_findings. */
export interface Findings {
  summary: string
  rootCause: string
  locations: FindingLocation[]
  /** the lines of code, log excerpts or command results the conclusion rests on */
  evidence: string[]
  fix?: string | null
  /** 0 to 100 */
  confidence: number
  notChecked: string[]
}

/** One step of the plan the model shows through update_plan. */
export interface PlanStep {
  text: string
  status: 'pending' | 'in_progress' | 'done' | 'skipped'
}

/** What the model intends to do and how far it is. It sends the whole plan each time it changes. */
export interface Plan {
  steps: PlanStep[]
}

export interface ToolDefinition {
  name: string
  description: string
}

/** One tool of a toolset the person can switch on or off. */
export interface ToolChoice {
  name: string
  description: string
  /** app: run by this app. bridge: run by Triage Bridge in VS Code. vscode: one of VS Code's own tools. */
  source: 'app' | 'vscode' | 'bridge'
  /** none: its calls run straight away. ask: they wait for approval. */
  approval: 'none' | 'ask'
  /** offered unless the person chose otherwise */
  selected: boolean
}

/** A named group of tools a prompt can be sent with. */
export interface Toolset {
  id: string
  label: string
  description: string
  tools: ToolDefinition[]
  /** some calls wait for approval, so auto-run applies */
  approvals: boolean
  /** the tools the person can pick from; absent when the set is fixed */
  choices?: ToolChoice[] | null
}

/** ok: it ran. failed: it ran and went wrong. blocked: the app refused to run it. denied: the person said no. */
export type ToolOutcome = 'ok' | 'failed' | 'blocked' | 'denied'

export type PromptEvent =
  | { type: 'chunk'; text: string }
  | { type: 'tool_call'; callId: string; name: string; input: Record<string, unknown> }
  | { type: 'tool_result'; callId: string; name: string; output: string; outcome?: ToolOutcome }
  /** the call waits for the person; always_ask is not covered by auto-run */
  | { type: 'approval_requested'; callId: string; level: 'ask' | 'always_ask'; reason?: string }
  | { type: 'approval_resolved'; callId: string; approved: boolean; by: 'you' | 'auto_run' | 'timeout' | 'cancel' }
  /** the model asks the person something and its tool call waits for the answer */
  | { type: 'question'; callId: string; question: string; options: string[]; why?: string | null }
  | { type: 'answered'; callId: string; answer?: string | null; by: 'you' | 'timeout' }
  | { type: 'findings'; callId: string; findings: Findings }
  /** the model's plan as it stands now; it takes the place of the one before */
  | { type: 'plan'; callId: string; plan: Plan }
  /** the model stopped without a conclusion and the app told it to carry on; its reply follows */
  | { type: 'nudged'; reason: 'stopped_early' | 'no_report' }
  | { type: 'parsed'; diagnosis: string; confidence: number }
  | { type: 'parse_error'; message: string }
  /** session: the agent's own id for the conversation, when the person can go back to it there */
  | { type: 'done'; model: string; toolRounds: number; durationMs?: number; session?: string | null }
  | { type: 'error'; code: string; message: string }

export type RunState = 'sending' | 'streaming' | 'done' | 'error'

/** One prompt and everything that came back for it, as shown on the page. */
export interface Run {
  /** stable key for React; the server id arrives once the prompt is accepted */
  key: string
  serverId?: string
  /** what was sent, without its pictures: those are in `images` */
  request: PromptRequest
  /** the pictures the person attached to it */
  images?: RunImage[]
  /** the agent it was sent to, as it was named then */
  agent: Pick<AgentInfo, 'id' | 'label'>
  events: PromptEvent[]
  /** when each event reached this page, in the same order; what "Worked for" is measured from */
  times: number[]
  state: RunState
  /** sent while the fake bridge was connected, so it proves nothing about the real agent */
  testMode: boolean
  startedAt: number
}

/** What the person picked for a session in the prompt box, as it stood when the session began. */
export interface Picks {
  repos: Array<{ name: string; branch?: string }>
  /** `context` is what the app sends; `name` is what the person reads */
  clusters: Array<{ context: string; name: string }>
}

/** One conversation with an agent: what the person said, in order, and what came back each time. */
export interface Session {
  /** stable key for React; the server's id for it arrives with the first answer */
  key: string
  /** the first thing the person said, shortened */
  title: string
  /** oldest first */
  runs: Run[]
  startedAt: number
  picks: Picks
  /** the server's id for it, known once its first prompt was accepted */
  conversation?: string
  /** it was picked in the sidebar and what was said in it is still being read from the app */
  opening?: SessionSummary
  /** why it could not be read */
  problem?: string
}

/** Where a session stands, as the app keeps it. Mirrors the backend's SessionSummary. */
export type SessionState = 'working' | 'waiting' | 'answered' | 'findings' | 'failed' | 'stopped' | 'interrupted'

/** One session the app keeps: enough to list it, without what was said. */
export interface SessionSummary {
  id: string
  title: string
  created: string
  updated: string
  /** how many times the person wrote */
  messages: number
  state: SessionState
  /** the agent that answered last, as it was named then */
  agent?: string
  repos: string[]
  /** the contexts of the picked clusters */
  clusters: string[]
}

export interface SessionList {
  /** newest first */
  sessions: SessionSummary[]
  /** where they are kept on this Mac; absent when they are not kept */
  folder?: string
}

/** One prompt of a kept session with everything the page was shown for it. */
export interface SavedTurn {
  id: string
  prompt: string
  skills: string[]
  /** the pictures attached to it; absent in a session kept before pictures could be attached */
  images?: SavedImage[]
  agent: string
  agentLabel: string
  modelId?: string
  structured: boolean
  autoRun: boolean
  testMode: boolean
  started: string
  events: PromptEvent[]
  /** when each event happened, in the same order; empty when that was not kept */
  times: number[]
}

/** A kept session as the page opens it. */
export interface SessionDetail {
  summary: SessionSummary
  turns: SavedTurn[]
  /** the prompt being answered now; its events are followed from the start instead of copied here */
  activeTurn?: string
}

/** Mirrors the backend's cluster slice (com.triage.agent.cluster.domain). */

export type LoginState = 'ok' | 'expired' | 'unreachable' | 'unknown'

export interface ClusterContext {
  name: string
  server?: string
  namespace?: string
  current: boolean
  login: LoginState
  user?: string
}

/** One cluster, whatever number of oc contexts point at it. */
export interface ClusterLogin {
  /** the API URL; absent for a context that names no cluster */
  server?: string
  /** a short name taken from the API host */
  name: string
  login: LoginState
  user?: string
  current: boolean
  /** the context to send for this cluster */
  context: string
  /** the projects its contexts name */
  namespaces: string[]
  /** how many contexts point at it */
  contexts: number
}

export interface ClusterStatus {
  ocAvailable: boolean
  ocPath?: string
  ocVersion?: string
  currentContext?: string
  contexts: ClusterContext[]
  /** the same contexts, one entry per cluster, the current one first */
  clusters: ClusterLogin[]
  /** a sentence the person can act on when something is missing */
  problem?: string
}

/** How a sign-in to a cluster went. */
export interface LoginResult {
  ok: boolean
  server?: string
  /** what oc said, or what to do about a failure */
  message: string
}

/** Mirrors the backend's workspace slice (com.triage.agent.workspace.domain). */

/** One repository in the workspace folder, as git reports it now. */
export interface Repo {
  /** its folder name in the workspace */
  name: string
  path: string
  /** where it was cloned from, without credentials */
  origin?: string
  host?: string
  /** absent when a commit is checked out by itself */
  branch?: string
  commit?: string
  committedAt?: string
  subject?: string
  upstream?: string
  ahead?: number
  /** commits on the remote that are not here, as of the last fetch */
  behind?: number
  /** files with uncommitted changes, untracked ones included */
  changedFiles: number
  fetchedAt?: string
}

export interface WorkspaceStatus {
  /** the folder repositories are cloned into, and where shell commands start */
  directory: string
  gitAvailable: boolean
  gitPath?: string
  gitVersion?: string
  /** what owner/name is cloned from */
  gitBase: string
  /** hosts a model may clone from without asking first */
  trustedHosts: string[]
  repos: Repo[]
  /** a sentence the person can act on when something is missing */
  problem?: string
}

/** The branches one repository can be switched to, the most recently committed to first. */
export interface RepoBranches {
  repo: string
  current?: string
  branches: string[]
  /** how many there are in all; the list may be shorter */
  total: number
  /** a sentence when the list could not be brought up to date */
  note?: string
}

/** Mirrors the backend's skill slice (com.triage.agent.skill.domain). */

/** A written way of doing one kind of job, attached to a message with "!". */
export interface Skill {
  id: string
  name: string
  description: string
  /** 'built-in', 'yours', or the folder name of the repository it comes from */
  source: string
  body: string
}

export interface Skills {
  skills: Skill[]
  /** where the person puts skills of their own */
  folder: string
}

/** What happened when a repository was asked for. */
export interface RepoResult {
  repo: Repo
  /** cloned by this request, rather than already there */
  cloned: boolean
  notes: string[]
  /** false when it is there but something asked for could not be done */
  ok: boolean
}

/** One repository of a saved project: its folder name, where to clone it from when it is missing, its branch. */
export interface ProjectRepo {
  name: string
  origin?: string
  branch?: string
}

/** One cluster of a saved project. `server` tells it apart across logins; `context` is the fallback. */
export interface ProjectCluster {
  server?: string
  context: string
  name: string
}

/** What a project is saved from: the prompt box's picks, under a name. */
export interface ProjectDraft {
  name: string
  repos: ProjectRepo[]
  clusters: ProjectCluster[]
  /** skill ids */
  skills: string[]
  /** the agent's id, when the project names one */
  agent?: string
}

/** A named set of repositories, clusters and skills, kept on this Mac so it is picked in one go. */
export interface Project extends ProjectDraft {
  id: string
  createdAt: string
  updatedAt: string
}

export interface ProjectList {
  projects: Project[]
  /** the folder they are kept in */
  place?: string
}
