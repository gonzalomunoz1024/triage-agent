/**
 * Wire protocol between the Triage Bridge extension and the Triage Agent app.
 * JSON messages over one WebSocket (the extension dials in to /ws/bridge).
 * The Java side mirrors these shapes in VsCodeBridgeAdapter; change both together.
 *
 * Protocol 2 pairs the two ends before any of these messages flow (see sealedChannel.ts): the
 * extension sends a nonce and a proof in the handshake headers, the app's first frame is a
 * WelcomeMessage in the clear, and every frame after that is sealed with the session key.
 */
export const PROTOCOL_VERSION = 2

export interface ModelInfo {
  id: string
  name: string
  vendor: string
  family: string
  version: string
  maxInputTokens: number
}

export interface ToolDefinition {
  name: string
  description: string
  /** JSON Schema for the tool's input object. */
  inputSchema?: Record<string, unknown>
}

/** A tool the bridge can run on the app's behalf, in this VS Code window. */
export interface BridgeTool extends ToolDefinition {
  /** `vscode`: registered in VS Code by Copilot or another extension. `bridge`: run by Triage Bridge itself. */
  source: 'vscode' | 'bridge'
  tags?: string[]
}

// ── extension → app ──────────────────────────────────────────────────────────

export interface HelloMessage {
  type: 'hello'
  protocol: number
  /** Versions and feature flags, shown in the app so problems can be diagnosed from one screen. */
  environment: Record<string, unknown>
  models: ModelInfo[]
}

export interface ModelsMessage {
  type: 'models'
  models: ModelInfo[]
}

export interface ChunkMessage {
  type: 'chunk'
  id: string
  text: string
}

export interface ToolCallMessage {
  type: 'tool_call'
  id: string
  callId: string
  name: string
  input: unknown
}

export interface DoneMessage {
  type: 'done'
  id: string
  model: ModelInfo
  toolRounds: number
}

export interface ErrorMessage {
  type: 'error'
  id: string
  code: string
  message: string
}

/** The tools this window can run for the app. Sent after hello, on request, and when the list changes. */
export interface ToolsMessage {
  type: 'tools'
  tools: BridgeTool[]
}

/** The answer to an InvokeToolMessage. */
export interface ToolOutputMessage {
  type: 'tool_output'
  id: string
  callId: string
  content: string
  /** True when the tool could not run or reported a failure. */
  failed: boolean
}

export type BridgeToApp =
  | HelloMessage
  | ModelsMessage
  | ToolsMessage
  | ChunkMessage
  | ToolCallMessage
  | ToolOutputMessage
  | DoneMessage
  | ErrorMessage

// ── app → extension ──────────────────────────────────────────────────────────

export interface PromptMessage {
  type: 'prompt'
  id: string
  prompt: string
  /** Exact model id from the hello/models list; omitted lets the extension choose. */
  modelId?: string
  tools?: ToolDefinition[]
  /** How many times the model may come back for more tool calls. The extension applies its own ceiling. */
  maxToolRounds?: number
}

export interface ToolResultMessage {
  type: 'tool_result'
  id: string
  callId: string
  content: string
}

export interface CancelMessage {
  type: 'cancel'
  id: string
}

export interface ListModelsMessage {
  type: 'list_models'
}

/**
 * The app's first frame, sent in the clear: its own nonce, and proof that it holds the pairing
 * token (an HMAC over both nonces). The extension talks to nothing that cannot send this.
 */
export interface WelcomeMessage {
  type: 'welcome'
  nonce: string
  proof: string
}

export interface ListToolsMessage {
  type: 'list_tools'
}

/**
 * Asks the bridge to run one of the tools it listed, as part of the prompt `id`. The app sends this
 * only after its own approval rules allowed the call.
 */
export interface InvokeToolMessage {
  type: 'invoke_tool'
  id: string
  callId: string
  name: string
  input: unknown
}

export type AppToBridge =
  | PromptMessage
  | ToolResultMessage
  | CancelMessage
  | ListModelsMessage
  | ListToolsMessage
  | InvokeToolMessage
