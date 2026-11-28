import type { ModelInfo, ToolDefinition } from './protocol'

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
  tools?: ToolDefinition[]
  maxToolRounds?: number
}

export interface RunCallbacks {
  onText(text: string): void
  /** Resolves with the tool's output, which is handed back to the model. */
  onToolCall(call: ToolCall): Promise<string>
}

export interface RunResult {
  model: ModelInfo
  toolRounds: number
}

/**
 * The one seam between the bridge and a language model. The real implementation wraps
 * VS Code's Language Model API (Copilot); the fake one lets the app be tested without VS Code.
 */
export interface LmGateway {
  listModels(): Promise<ModelInfo[]>
  run(request: RunRequest, callbacks: RunCallbacks, signal: AbortSignal): Promise<RunResult>
  /** Turns anything thrown by run() into a code and a message a person can act on. */
  describeError(error: unknown): { code: string; message: string }
}
