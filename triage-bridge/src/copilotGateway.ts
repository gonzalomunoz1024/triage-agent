import * as vscode from 'vscode'
import { GatewayError, type LmGateway, type RunCallbacks, type RunRequest, type RunResult } from './lm'
import type { ModelInfo } from './protocol'

const VENDOR = 'copilot'
const MAX_TOOL_ROUNDS = 8
const JUSTIFICATION =
  'Triage Agent uses Copilot to analyse the issue you submitted in the Triage Agent app.'

/** Reaches GitHub Copilot through VS Code's official Language Model API (vscode.lm). */
export class CopilotGateway implements LmGateway {
  async listModels(): Promise<ModelInfo[]> {
    if (!lmApiAvailable()) return []
    const models = await vscode.lm.selectChatModels({ vendor: VENDOR })
    return models.map(toInfo)
  }

  /** Every chat model VS Code exposes, whatever the vendor. Diagnostics only. */
  async listAllVendors(): Promise<string[]> {
    if (!lmApiAvailable()) return []
    const models = await vscode.lm.selectChatModels()
    return [...new Set(models.map((m) => `${m.vendor}/${m.family}`))].sort()
  }

  async run(request: RunRequest, callbacks: RunCallbacks, signal: AbortSignal): Promise<RunResult> {
    const model = await this.pickModel(request.modelId)
    const cancellation = new vscode.CancellationTokenSource()
    const onAbort = () => cancellation.cancel()
    signal.addEventListener('abort', onAbort)

    try {
      const options: vscode.LanguageModelChatRequestOptions = { justification: JUSTIFICATION }
      if (request.tools?.length) {
        if (!toolApiAvailable()) {
          throw new GatewayError(
            'tools_unsupported',
            'This VS Code version does not support tool calls for extensions. Update VS Code to 1.95 or later.',
          )
        }
        options.tools = request.tools.map((tool) => ({
          name: tool.name,
          description: tool.description,
          inputSchema: tool.inputSchema,
        }))
        options.toolMode = vscode.LanguageModelChatToolMode.Auto
      }

      // The Language Model API has no system role, so instructions travel in the user message.
      const messages = [vscode.LanguageModelChatMessage.User(request.prompt)]
      let toolRounds = 0

      for (;;) {
        const response = await model.sendRequest(messages, options, cancellation.token)
        const toolCalls: vscode.LanguageModelToolCallPart[] = []
        let text = ''
        for await (const part of response.stream) {
          if (part instanceof vscode.LanguageModelTextPart) {
            text += part.value
            callbacks.onText(part.value)
          } else if (part instanceof vscode.LanguageModelToolCallPart) {
            toolCalls.push(part)
          }
        }
        if (toolCalls.length === 0) break
        if (toolRounds >= MAX_TOOL_ROUNDS) {
          throw new GatewayError('too_many_tool_rounds', `Stopped after ${MAX_TOOL_ROUNDS} rounds of tool calls.`)
        }
        toolRounds += 1

        const assistantParts: Array<vscode.LanguageModelTextPart | vscode.LanguageModelToolCallPart> = []
        if (text) assistantParts.push(new vscode.LanguageModelTextPart(text))
        assistantParts.push(...toolCalls)
        messages.push(vscode.LanguageModelChatMessage.Assistant(assistantParts))

        const results: vscode.LanguageModelToolResultPart[] = []
        for (const call of toolCalls) {
          const output = await callbacks.onToolCall({ callId: call.callId, name: call.name, input: call.input })
          results.push(
            new vscode.LanguageModelToolResultPart(call.callId, [new vscode.LanguageModelTextPart(output)]),
          )
        }
        messages.push(vscode.LanguageModelChatMessage.User(results))
      }

      return { model: toInfo(model), toolRounds }
    } finally {
      signal.removeEventListener('abort', onAbort)
      cancellation.dispose()
    }
  }

  describeError(error: unknown): { code: string; message: string } {
    if (error instanceof GatewayError) return { code: error.code, message: error.message }
    if (error instanceof vscode.LanguageModelError) {
      const detail = error.message ? ` (${error.message})` : ''
      switch (error.code) {
        case vscode.LanguageModelError.NoPermissions.name:
          return {
            code: 'no_permission',
            message:
              'Copilot access has not been approved for Triage Bridge. In VS Code run "Triage Bridge: Ping Copilot" and choose Allow.' +
              detail,
          }
        case vscode.LanguageModelError.Blocked.name:
          return {
            code: 'blocked',
            message: 'Copilot blocked this request. This usually means quota, a rate limit or a content filter.' + detail,
          }
        case vscode.LanguageModelError.NotFound.name:
          return { code: 'model_not_found', message: 'Copilot could not find the requested model.' + detail }
        default:
          return { code: 'copilot_error', message: `Copilot returned an error: ${error.code}` + detail }
      }
    }
    if (error instanceof vscode.CancellationError) {
      return { code: 'cancelled', message: 'The request was cancelled.' }
    }
    return { code: 'bridge_error', message: error instanceof Error ? error.message : String(error) }
  }

  private async pickModel(modelId: string | undefined): Promise<vscode.LanguageModelChat> {
    if (!lmApiAvailable()) {
      throw new GatewayError('lm_api_missing', 'This VS Code does not provide the Language Model API (needs 1.90 or later).')
    }
    const models = await vscode.lm.selectChatModels({ vendor: VENDOR })
    if (models.length === 0) {
      throw new GatewayError(
        'no_models',
        'VS Code lists no Copilot chat models. Check that GitHub Copilot Chat is installed, signed in, and allowed by your organization.',
      )
    }
    if (modelId) {
      const exact = models.find((m) => m.id === modelId)
      if (!exact) throw new GatewayError('model_not_found', `Copilot model "${modelId}" is not available in this VS Code.`)
      return exact
    }
    const family = vscode.workspace.getConfiguration('triageBridge').get<string>('preferredModelFamily', '').trim()
    return (family ? models.find((m) => m.family === family) : undefined) ?? models[0]
  }
}

export function lmApiAvailable(): boolean {
  return typeof vscode.lm?.selectChatModels === 'function'
}

export function toolApiAvailable(): boolean {
  return typeof vscode.LanguageModelToolCallPart === 'function' && typeof vscode.LanguageModelToolResultPart === 'function'
}

function toInfo(model: vscode.LanguageModelChat): ModelInfo {
  return {
    id: model.id,
    name: model.name,
    vendor: model.vendor,
    family: model.family,
    version: model.version,
    maxInputTokens: model.maxInputTokens,
  }
}
