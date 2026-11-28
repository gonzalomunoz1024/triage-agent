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
  workload?: string
  since?: string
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

export type EvidenceKind = 'CLUSTER' | 'LOGS' | 'REPOSITORY' | 'IMAGE' | 'MANIFEST'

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
  verification?: string
  needs_human?: string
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
  kind: 'step' | 'devin' | 'user' | 'warning' | 'error'
  text: string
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
}

export interface DevinStatus {
  configured: boolean
  problem?: string
  apiHost?: string
  orgId?: string
  auth?: 'oauth' | 'token'
  reachable?: boolean
}

export interface Playbook {
  playbookId?: string
  title?: string
  body?: string
  macro?: string
}
