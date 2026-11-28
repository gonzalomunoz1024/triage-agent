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
  offerTools: boolean
}

export type PromptEvent =
  | { type: 'chunk'; text: string }
  | { type: 'tool_call'; name: string; input: Record<string, unknown> }
  | { type: 'tool_result'; name: string; output: string }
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
