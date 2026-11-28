/** Mirrors the backend's bridge slice (com.triage.agent.bridge.domain). */

export interface ModelInfo {
  id: string
  name: string
  vendor: string
  family: string
  version: string
  maxInputTokens: number
}

export interface BridgeStatus {
  connected: boolean
  /** VS Code windows connected; each runs its own copy of the extension */
  windows: number
  connectedSince?: string
  /** true when the fake bridge is connected instead of VS Code */
  testMode: boolean
  environment: Record<string, unknown>
  models: ModelInfo[]
  pairingTokenFile: string
}

export interface PromptRequest {
  prompt: string
  modelId?: string
  structured: boolean
  /** id of the toolset the model may call; left out for none */
  toolset?: string
  /** approve tool calls without asking, except the ones that always ask */
  autoRun?: boolean
  /** names of the tools to offer from a toolset with choices; left out for its defaults */
  tools?: string[]
}

export interface ToolDefinition {
  name: string
  description: string
}

/** One tool of a toolset the person can switch on or off. */
export interface ToolChoice {
  name: string
  description: string
  /** vscode: registered in VS Code. bridge: run by Triage Bridge itself. */
  source: 'vscode' | 'bridge'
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
  | { type: 'parsed'; diagnosis: string; confidence: number }
  | { type: 'parse_error'; message: string }
  | { type: 'done'; model: string; toolRounds: number; durationMs?: number }
  | { type: 'error'; code: string; message: string }

export type RunState = 'sending' | 'streaming' | 'done' | 'error'

/** One prompt and everything that came back for it, as shown on the page. */
export interface Run {
  /** stable key for React; the server id arrives once the prompt is accepted */
  key: string
  serverId?: string
  request: PromptRequest
  events: PromptEvent[]
  state: RunState
  /** sent while the fake bridge was connected, so it proves nothing about Copilot */
  testMode: boolean
  startedAt: number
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

export interface ClusterStatus {
  ocAvailable: boolean
  ocPath?: string
  ocVersion?: string
  currentContext?: string
  contexts: ClusterContext[]
  /** a sentence the person can act on when something is missing */
  problem?: string
}
