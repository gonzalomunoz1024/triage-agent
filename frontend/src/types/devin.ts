/** Mirrors the backend's Devin slice (com.triage.agent.devin.domain). */

export type RepoRole = 'CODE' | 'DEPLOY'

export interface RepoTarget {
  repo: string
  branch?: string
  role: RepoRole
  /** Devin's organization has this repository synced; otherwise the app fetches and uploads it */
  devinHasAccess: boolean
  localPath?: string
}

export interface ClusterTarget {
  context?: string
  namespace?: string
  /** one or more, separated by spaces: a deployment, kind/name, a pod, or a label selector */
  workload?: string
  since?: string
  /** the environment's name as the team says it; only told to Devin */
  environment?: string
  /** this environment's values file in the deploy repository; only told to Devin */
  valuesFile?: string
}

export type PlaybookMode = 'EXISTING' | 'GENERATE' | 'NONE'

export interface PlaybookChoice {
  mode: PlaybookMode
  playbookId?: string
  customBody?: string
}

export interface ImageInput {
  name: string
  dataUrl: string
}

export interface DevinTriageRequest {
  title?: string
  issue: string
  images: ImageInput[]
  repos: RepoTarget[]
  cluster: ClusterTarget
  playbook: PlaybookChoice
  maxAcuLimit?: number
  reviewBeforeSending: boolean
  /** run Devin's follow-up oc commands without asking, when they stay inside this triage's namespace */
  autoCollect?: boolean
  /** Devin's mode for the session; absent for the default */
  mode?: string
  /** the skills attached in the prompt box; Devin is told to follow them */
  skills?: Guidance[]
}

/** A skill as Devin is given it. */
export interface Guidance {
  name: string
  body: string
}

export type TriageStage =
  | 'GATHERING'
  | 'REVIEW'
  | 'UPLOADING'
  | 'STARTING'
  | 'RUNNING'
  | 'NEEDS_YOU'
  | 'SUSPENDED'
  | 'DONE'
  | 'FAILED'
  | 'CANCELLED'

/** COMMAND: what a command printed that ran in a shell on this Mac, asked for after the start. */
export type EvidenceKind = 'CLUSTER' | 'LOGS' | 'COMMAND' | 'REPOSITORY' | 'IMAGE' | 'MANIFEST' | 'BUNDLE'

export interface EvidenceItem {
  name: string
  kind: EvidenceKind
  description: string
  command?: string
  bytes: number
  ok: boolean
}

export interface Attachment {
  name: string
  url: string
  bytes: number
  /** the file name Devin has it under, when a picture got through only as a smaller copy */
  sentAs?: string
}

export interface PlaybookInfo {
  playbookId?: string
  source: 'PROVIDED' | 'GENERATED' | 'REUSED' | 'INLINE' | 'NONE'
  title?: string
  body?: string
  note?: string
}

export interface TriageOutput {
  summary?: string
  root_cause?: string
  category?: string
  confidence?: number
  evidence?: string[]
  suspected_files?: string[]
  fix?: string
  fix_repo?: string
  pull_request_url?: string
  /** a unified diff, when Devin could not push the change itself */
  patch?: string
  verification?: string
  needs_human?: string
}

/** One step of Devin's plan, as Devin reports it. */
export interface DevinStep {
  text: string
  status: 'pending' | 'in_progress' | 'done' | 'skipped'
}

/** What Devin says it is doing: it keeps this current in its structured output while it works. */
export interface DevinProgress {
  /** one sentence on what it is doing right now */
  now?: string
  steps: DevinStep[]
}

/** How the app follows the session: Devin pushes nothing, so the app asks. */
export interface DevinWatch {
  /** when Devin last answered a check */
  checkedAt?: string
  /** when a check last found something new */
  changedAt?: string
  /** when the next check is due; absent while the session is not being followed */
  nextCheckAt?: string
  checks: number
  /** why the newest check failed */
  problem?: string
}

export interface DevinSession {
  sessionId: string
  url?: string
  title?: string
  status?: string
  statusDetail?: string
  acusConsumed: number
  pullRequests: { url: string; state?: string }[]
  structuredOutput?: TriageOutput
}

export interface TimelineEntry {
  at: string
  /** progress: Devin started a step of its plan */
  kind: 'step' | 'devin' | 'progress' | 'user' | 'warning' | 'error'
  text: string
  /** the gathered files that went with this line, by name: the pictures of a message */
  files?: string[]
}

export type EvidenceRequestStatus = 'PENDING' | 'RUNNING' | 'SENT' | 'DECLINED' | 'FAILED'

export interface EvidenceCommand {
  /** the command as it was asked for */
  line: string
  /** for an oc command, what runs after oc, with the namespace and cluster added; empty for other kinds */
  args: string[]
  /** the rules of its kind let it run at all */
  allowed: boolean
  /** why it is not allowed */
  reason?: string
  /** it stays inside the triage's own namespace and cluster */
  inScope: boolean
  /** the file its output was saved to, once run */
  file?: string
  ok?: boolean
  /** which kind of command it is: oc (read-only, no shell), shell (any command line), or a kind added later */
  kind: 'oc' | 'shell' | (string & {})
  /**
   * How freely it may run, when it is allowed. ask: the switch for its kind lets it run without
   * asking. always_ask: it waits for the person whatever is switched on.
   */
  risk?: 'ask' | 'always_ask'
  /** one short sentence on why it asks */
  riskReason?: string
}

/** Commands this Mac was asked to run after the session started, by Devin or by the person. */
export interface EvidenceRequest {
  id: string
  askedBy: 'devin' | 'user'
  askedAt: string
  commands: EvidenceCommand[]
  status: EvidenceRequestStatus
  note?: string
}

export interface DevinTriage {
  id: string
  createdAt: string
  updatedAt: string
  request: DevinTriageRequest
  stage: TriageStage
  stageNote?: string
  evidence: EvidenceItem[]
  attachments: Attachment[]
  playbook: PlaybookInfo
  session?: DevinSession
  liveStatus?: string
  timeline: TimelineEntry[]
  error?: string
  /** what the app noticed while collecting, in plain sentences */
  observations: string[]
  requests: EvidenceRequest[]
  /** read-only oc commands Devin asks for inside the triage's namespace and cluster run without asking */
  autoCollect: boolean
  /** the other commands Devin asks for run without asking, except the ones that always ask */
  autoRun: boolean
  /** why this triage always stops for review and always asks; absent when it does not */
  guard?: string
  /** how the evidence reached Devin: attached as files, or inline as messages */
  delivery?: 'attached' | 'inline'
  /** evidence messages that did not reach Devin, by the name of the file that keeps each; empty when all arrived */
  unsent?: string[]
  /** Devin's plan and what it is doing now, once it has said */
  progress?: DevinProgress
  watch?: DevinWatch
}

export interface DevinStatus {
  configured: boolean
  problem?: string
  apiHost?: string
  orgId?: string
  auth?: 'oauth' | 'token'
  reachable?: boolean
  /** calls go to a stand-in on this Mac, not to Devin */
  standIn: boolean
  /** the mode sessions start in unless a triage picks another */
  mode?: string
  /** Devin may ask this Mac to run commands in a shell, not only read-only oc commands */
  shellCommands?: boolean
}

/** One line of the set-up check. */
export interface DevinCheck {
  id: 'settings' | 'connect' | 'uploads' | 'playbooks' | 'oc' | 'git'
  title: string
  /** untested: only trying it tells, and it has not been tried */
  state: 'ok' | 'warning' | 'failed' | 'untested'
  detail: string
}

/** One environment a deploy repository releases to, read from its values file. */
export interface DeployEnvironment {
  group: string
  env: string
  infra: string
  namespace?: string
  clusterUrl?: string
  valuesFile: string
  /** the oc login on this Mac for that cluster, when there is one */
  context?: string
}

export interface Playbook {
  playbookId?: string
  title?: string
  body?: string
  macro?: string
}
