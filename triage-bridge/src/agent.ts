import type { AgentInfo, HistoryMessage, ImageRef, ModelInfo, ToolDefinition } from './protocol'

/** A failure with a stable code the app can show and act on. */
export class GatewayError extends Error {
  constructor(
    readonly code: string,
    message: string,
  ) {
    super(message)
    this.name = 'GatewayError'
  }
}

export interface ToolCall {
  callId: string
  name: string
  input: unknown
}

export interface RunRequest {
  prompt: string
  modelId?: string
  /** The agent's own id of the conversation to continue, from an earlier RunResult.session. */
  session?: string
  /** What was said before `prompt`, oldest first, for an agent that takes it (AgentInfo.history). */
  history?: HistoryMessage[]
  /** The pictures that go with `prompt`, for the gateway to show its model when the model takes pictures. */
  images?: ImageRef[]
  tools?: ToolDefinition[]
  maxToolRounds?: number
}

export interface RunCallbacks {
  onText(text: string): void
  /** Resolves with the tool's output, which is handed back to the model. */
  onToolCall(call: ToolCall): Promise<string>
  /** The run is at work with nothing to show yet (thinking, retrying). Safe to call often. */
  onActivity?(): void
}

export interface RunResult {
  model: ModelInfo
  toolRounds: number
  /** The agent's own id for the conversation, when the person can go back to it there. */
  session?: string
}

/**
 * The one seam between the bridge and an AI agent. Everything else (the connection to the app, the
 * pairing, tool calls, cancelling, error reports) is shared, so adding an agent means writing one
 * of these and listing it where the bridge is created.
 *
 * The app owns the tools. A gateway offers `request.tools` to its agent in whatever way that agent
 * takes tools, and sends every call through `callbacks.onToolCall`; it never runs one itself.
 */
export interface AgentGateway {
  /** Stable id the app sends with a prompt, for example `copilot`. */
  readonly id: string
  readonly label: string
  /** Where the agent stands right now. Must not throw: a problem is part of the answer. */
  describe(): Promise<AgentInfo>
  run(request: RunRequest, callbacks: RunCallbacks, signal: AbortSignal): Promise<RunResult>
  /** Turns anything thrown by run() into a code and a message a person can act on. */
  describeError(error: unknown): { code: string; message: string }
}

/** The fallback every gateway ends its describeError with. */
export function describeUnknownError(error: unknown): { code: string; message: string } {
  if (error instanceof GatewayError) return { code: error.code, message: error.message }
  return { code: 'bridge_error', message: error instanceof Error ? error.message : String(error) }
}

// ── the tool round budget, the same for every agent ──────────────────────────────

const DEFAULT_TOOL_ROUNDS = 8
const TOOL_ROUNDS_CEILING = 50

/** How many times the agent may come back for more tool calls: what the app asked for, within reason. */
export function clampRounds(requested: number | undefined): number {
  if (typeof requested !== 'number' || !Number.isFinite(requested)) return DEFAULT_TOOL_ROUNDS
  return Math.min(TOOL_ROUNDS_CEILING, Math.max(1, Math.floor(requested)))
}

/**
 * What a tool call is answered with once the rounds are used up. The call is not run, so the model
 * can still conclude from what it has. A model that asks again anyway fails the run.
 */
export function budgetNotice(maxRounds: number): string {
  return (
    `Not run: the limit of ${maxRounds} tool rounds for this request is used up. ` +
    'Do not call more tools. Answer now from what you have gathered, and say what you could not check.'
  )
}

export function tooManyRounds(maxRounds: number): GatewayError {
  return new GatewayError('too_many_tool_rounds', `Stopped after ${maxRounds} rounds of tool calls.`)
}

// ── one question, to prove an agent answers at all ───────────────────────────────

export interface PingResult {
  answer: string
  model: ModelInfo
}

/** Sends a one-word prompt with no tools. Used by the "Ping" commands in VS Code. */
export async function ping(gateway: AgentGateway, signal: AbortSignal): Promise<PingResult> {
  let answer = ''
  const result = await gateway.run(
    { prompt: 'Reply with the single word: ok' },
    { onText: (text) => (answer += text), onToolCall: async () => '' },
    signal,
  )
  return { answer: answer.trim().slice(0, 80) || '(empty answer)', model: result.model }
}
