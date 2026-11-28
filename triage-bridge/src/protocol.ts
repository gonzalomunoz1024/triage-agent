/**
 * Wire protocol between the Triage Bridge extension and the Triage Agent app.
 * JSON text frames over one WebSocket (the extension dials in to /ws/bridge).
 * The Java side mirrors these shapes in VsCodeBridgeAdapter; change both together.
 */
export const PROTOCOL_VERSION = 1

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

export type BridgeToApp =
  | HelloMessage
  | ModelsMessage
  | ChunkMessage
  | ToolCallMessage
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

export type AppToBridge = PromptMessage | ToolResultMessage | CancelMessage | ListModelsMessage
