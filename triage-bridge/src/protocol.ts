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

/**
 * One AI agent this bridge can hand a prompt to, and where it stands right now. Copilot is reached
 * through VS Code's Language Model API, Claude by running Claude Code; the app treats them alike.
 */
export interface AgentInfo {
  /** Stable id the app sends back with a prompt, for example `copilot` or `claude`. */
  id: string
  label: string
  /** Whether a prompt can be sent to it now. */
  available: boolean
  /** When it is not available: one sentence the person can act on. */
  problem?: string
  /** The models the person can pick from. Leaving the choice out lets the agent decide. */
  models: ModelInfo[]
  /**
   * True when a prompt to it may carry `history`, the conversation so far. An agent without it
   * continues its own conversation (`session`), or is sent the earlier messages as text.
   */
  history?: boolean
  /** Versions and paths, shown in the app so a problem can be diagnosed from one screen. No secrets. */
  details?: Record<string, unknown>
}

/** A tool the bridge can run on the app's behalf, in this VS Code window. */
export interface BridgeTool extends ToolDefinition {
  /** `vscode`: registered in VS Code by Copilot or another extension. `bridge`: run by Triage Bridge itself. */
  source: 'vscode' | 'bridge'
  tags?: string[]
}

/** A tool the model asked for, in an earlier reply. */
export interface HistoryCall {
  callId: string
  name: string
  input: unknown
}

/** What that tool handed back to the model. */
export interface HistoryResult {
  callId: string
  name?: string
  content: string
}

/**
 * A picture the person attached to a message, as a file on this machine. The app saves it; the
 * bridge reads it and shows it to a model that takes pictures. What the message says already
 * names it, so a model that cannot be shown it still knows it is there.
 */
export interface ImageRef {
  /** The file's full path. */
  path: string
  /** What the app took it for, for example `image/png`. The bridge goes by the file's own first bytes. */
  mimeType: string
  /** What the model was told the picture is called, for example `uploads/login-error.png`. */
  name: string
}

/**
 * One message of a conversation, as the app keeps it. An assistant message may carry tool calls;
 * the user message right after it then carries their results, one per call.
 */
export interface HistoryMessage {
  role: 'user' | 'assistant'
  text?: string
  calls?: HistoryCall[]
  results?: HistoryResult[]
  /** The pictures the person attached to this message. Only on a message of theirs. */
  images?: ImageRef[]
}

// ── extension → app ──────────────────────────────────────────────────────────

export interface HelloMessage {
  type: 'hello'
  protocol: number
  /** Versions and feature flags, shown in the app so problems can be diagnosed from one screen. */
  environment: Record<string, unknown>
  /** Copilot's models. Kept for apps older than the agent list; newer ones read `agents`. */
  models: ModelInfo[]
  agents: AgentInfo[]
}

/** Copilot's models again, for apps older than the agent list. */
export interface ModelsMessage {
  type: 'models'
  models: ModelInfo[]
}

/** Every agent and its state. Sent after hello, on request, and whenever something changed. */
export interface AgentsMessage {
  type: 'agents'
  agents: AgentInfo[]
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
  /** The agent's own id for this conversation, when it keeps one the person can go back to. */
  session?: string
}

/**
 * The run is still at work although nothing new can be shown: the model is thinking, or the agent
 * is retrying a request. Stops the app from treating a long silence as a hung run.
 */
export interface AliveMessage {
  type: 'alive'
  id: string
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
  | AgentsMessage
  | ToolsMessage
  | ChunkMessage
  | AliveMessage
  | ToolCallMessage
  | ToolOutputMessage
  | DoneMessage
  | ErrorMessage

// ── app → extension ──────────────────────────────────────────────────────────

export interface PromptMessage {
  type: 'prompt'
  id: string
  prompt: string
  /** Id of the agent to run it, from the agent list; omitted means Copilot. */
  agent?: string
  /** Exact model id from that agent's model list; omitted lets the agent choose. */
  modelId?: string
  /**
   * Continues the agent's own conversation with this id, from an earlier DoneMessage.session, so
   * the prompt can be only what is new. An agent that keeps no conversations ignores it; one that
   * no longer has this conversation fails the run with the code `session_not_found`.
   */
  session?: string
  /**
   * What was said before `prompt` in the app's session, oldest first: the person's messages, the
   * model's replies, and every tool call with its result. Only sent to an agent whose AgentInfo
   * says `history`.
   */
  history?: HistoryMessage[]
  /**
   * The pictures the person attached to `prompt`. Sent by an app from 0.0.6 on; an extension from
   * before that ignores them, and the model then only has their paths, which `prompt` names.
   */
  images?: ImageRef[]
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

export interface ListAgentsMessage {
  type: 'list_agents'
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
  | ListAgentsMessage
  | ListToolsMessage
  | InvokeToolMessage
