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
}

export interface ToolDefinition {
  name: string
  description: string
}

/** A named group of tools a prompt can be sent with. */
export interface Toolset {
  id: string
  label: string
  description: string
  tools: ToolDefinition[]
}

/** ok: it ran. failed: it ran and went wrong. blocked: the app refused to run it. */
export type ToolOutcome = 'ok' | 'failed' | 'blocked'

export type PromptEvent =
  | { type: 'chunk'; text: string }
  | { type: 'tool_call'; callId: string; name: string; input: Record<string, unknown> }
  | { type: 'tool_result'; callId: string; name: string; output: string; outcome?: ToolOutcome }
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
