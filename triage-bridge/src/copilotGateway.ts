import * as vscode from 'vscode'
import {
  budgetNotice,
  clampRounds,
  describeUnknownError,
  GatewayError,
  tooManyRounds,
  type AgentGateway,
  type RunCallbacks,
  type RunRequest,
  type RunResult,
} from './agent'
import { conversationBudget, fitHistory } from './history'
import { loadImage, withNotShown, type LoadedImage } from './images'
import type { AgentInfo, HistoryMessage, ModelInfo } from './protocol'

const VENDOR = 'copilot'
const JUSTIFICATION =
  'Triage Agent uses Copilot to analyse the issue you submitted in the Triage Agent app.'

/** Why a model is not shown a picture, when the reason is not the picture's own. Each ends a sentence that names the picture. */
const NO_IMAGE_API = 'this version of VS Code cannot hand a picture to a model'
const MODEL_REFUSED = 'this model did not take the request while it carried pictures'
const NOT_READ = 'it was not read for this request'

/**
 * The part of the Language Model API that carries a picture. It is newer than the VS Code this
 * extension is built against, so it is looked for when a prompt runs and not counted on.
 */
interface DataPartApi {
  image(data: Uint8Array, mime: string): unknown
}

function dataPartApi(): DataPartApi | undefined {
  const api = (vscode as unknown as { LanguageModelDataPart?: Partial<DataPartApi> }).LanguageModelDataPart
  return typeof api?.image === 'function' ? (api as DataPartApi) : undefined
}

/** Whether this VS Code can hand a picture to a model at all. Whether a model takes one is only known by trying. */
export function imageApiAvailable(): boolean {
  return dataPartApi() !== undefined
}

/** The pictures of a conversation as they reach a model. */
export interface PictureSource {
  /** Each picture as it was read from disk, by its path. */
  read: ReadonlyMap<string, LoadedImage>
  /** Set when no picture is handed over at all: why, in words that end a sentence naming the picture. */
  withheld?: string
}

/** Reads every picture a conversation names, each file once however often it is named. */
async function readPictures(conversation: HistoryMessage[]): Promise<Map<string, LoadedImage>> {
  const read = new Map<string, LoadedImage>()
  for (const message of conversation) {
    for (const image of message.images ?? []) {
      if (!read.has(image.path)) read.set(image.path, await loadImage(image))
    }
  }
  return read
}

/** An error that would be the same without the pictures: the request was stopped, or was never allowed. */
function notAboutPictures(error: unknown): boolean {
  if (error instanceof vscode.CancellationError) return true
  if (!(error instanceof vscode.LanguageModelError)) return false
  return error.code === vscode.LanguageModelError.NoPermissions.name || error.code === vscode.LanguageModelError.NotFound.name
}

/** Reaches GitHub Copilot through VS Code's official Language Model API (vscode.lm). */
export class CopilotGateway implements AgentGateway {
  readonly id = 'copilot'
  readonly label = 'Copilot'

  async describe(): Promise<AgentInfo> {
    // a prompt may bring the session so far: the Language Model API takes a list of messages
    const about = { id: this.id, label: this.label, history: true }
    if (!lmApiAvailable()) {
      return {
        ...about,
        available: false,
        problem: 'This VS Code has no Language Model API, so extensions cannot reach Copilot. It needs VS Code 1.95 or later.',
        models: [],
      }
    }
    let models: ModelInfo[]
    try {
      models = await this.listModels()
    } catch (error) {
      return { ...about, available: false, problem: this.describeError(error).message, models: [] }
    }
    if (models.length === 0) {
      return {
        ...about,
        available: false,
        problem: 'Copilot lists no models yet. In VS Code run "Triage Bridge: Ping Copilot" and choose Allow.',
        models,
      }
    }
    return { ...about, available: true, models }
  }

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

      // The Language Model API has no system role, so instructions travel in the first user message.
      // The conversation is kept as plain data and turned into messages for each request, so that
      // one that outgrows the model can be cut down without losing track of which result answers
      // which call.
      const conversation: HistoryMessage[] = [
        ...(request.history ?? []),
        { role: 'user', text: request.prompt, ...(request.images?.length ? { images: request.images } : {}) },
      ]
      const budget = conversationBudget(model.maxInputTokens, JSON.stringify(options.tools ?? []).length)
      const maxRounds = clampRounds(request.maxToolRounds)
      let toolRounds = 0
      let budgetNoticeSent = false
      // The pictures are read once for the whole run. Where one cannot be shown, the message it
      // came with says so, and the model works from the path the app gave it.
      const pictures: PictureSource = imageApiAvailable()
        ? { read: await readPictures(conversation) }
        : { read: new Map(), withheld: NO_IMAGE_API }

      for (;;) {
        const rendered = renderMessages(fitHistory(conversation, budget), pictures)
        const toolCalls: vscode.LanguageModelToolCallPart[] = []
        let text = ''
        let cameBack = false
        try {
          const response = await model.sendRequest(rendered.messages, options, cancellation.token)
          for await (const part of response.stream) {
            if (part instanceof vscode.LanguageModelTextPart) {
              cameBack = true
              text += part.value
              callbacks.onText(part.value)
            } else if (part instanceof vscode.LanguageModelToolCallPart) {
              cameBack = true
              toolCalls.push(part)
            }
          }
        } catch (error) {
          // A model that does not take pictures refuses the whole request, in words that differ
          // from model to model. So a request that carried pictures and brought nothing back is
          // sent once more without them, and they stay out for the rest of the run.
          if (rendered.pictures > 0 && !cameBack && !pictures.withheld && !signal.aborted && !notAboutPictures(error)) {
            pictures.withheld = MODEL_REFUSED
            continue
          }
          throw error
        }
        if (toolCalls.length === 0) break

        conversation.push({
          role: 'assistant',
          text,
          calls: toolCalls.map((call) => ({ callId: call.callId, name: call.name, input: call.input })),
        })

        const results: NonNullable<HistoryMessage['results']> = []
        if (toolRounds >= maxRounds) {
          // Out of rounds: answer the calls without running them, so the model can still conclude
          // from what it has. If it asks again anyway, the run fails.
          if (budgetNoticeSent) throw tooManyRounds(maxRounds)
          budgetNoticeSent = true
          for (const call of toolCalls) results.push({ callId: call.callId, name: call.name, content: budgetNotice(maxRounds) })
        } else {
          toolRounds += 1
          for (const call of toolCalls) {
            const output = await callbacks.onToolCall({ callId: call.callId, name: call.name, input: call.input })
            results.push({ callId: call.callId, name: call.name, content: output })
          }
        }
        conversation.push({ role: 'user', results })
      }

      return { model: toInfo(model), toolRounds }
    } finally {
      signal.removeEventListener('abort', onAbort)
      cancellation.dispose()
    }
  }

  describeError(error: unknown): { code: string; message: string } {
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
    return describeUnknownError(error)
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

/**
 * A conversation as the Language Model API takes it. Models expect the two sides to take turns,
 * so what the user side says in a row becomes one message: tool results and the words that follow
 * them travel together. A picture goes in front of the words it was attached to.
 *
 * @param pictures the pictures as they were read; left out, none is shown and each message says so
 */
export function toChatMessages(conversation: HistoryMessage[], pictures?: PictureSource): vscode.LanguageModelChatMessage[] {
  return renderMessages(conversation, pictures).messages
}

/** The messages, and how many pictures they carry. */
function renderMessages(conversation: HistoryMessage[], source?: PictureSource): { messages: vscode.LanguageModelChatMessage[]; pictures: number } {
  type UserPart = vscode.LanguageModelTextPart | vscode.LanguageModelToolResultPart
  const api = dataPartApi()
  const messages: vscode.LanguageModelChatMessage[] = []
  let pictures = 0
  let user: UserPart[] = []
  const endUserTurn = () => {
    if (user.length === 0) return
    const onlyText = user.every((part) => part instanceof vscode.LanguageModelTextPart)
    messages.push(
      vscode.LanguageModelChatMessage.User(
        onlyText ? user.map((part) => (part as vscode.LanguageModelTextPart).value).join('\n\n') : user,
      ),
    )
    user = []
  }
  for (const message of conversation) {
    if (message.role === 'assistant') {
      const parts: Array<vscode.LanguageModelTextPart | vscode.LanguageModelToolCallPart> = []
      if (message.text) parts.push(new vscode.LanguageModelTextPart(message.text))
      for (const call of message.calls ?? []) {
        parts.push(new vscode.LanguageModelToolCallPart(call.callId, call.name, (call.input ?? {}) as object))
      }
      // a reply with nothing in it is not something a model accepts back
      if (parts.length === 0) continue
      endUserTurn()
      messages.push(vscode.LanguageModelChatMessage.Assistant(parts))
      continue
    }
    for (const result of message.results ?? []) {
      user.push(new vscode.LanguageModelToolResultPart(result.callId, [new vscode.LanguageModelTextPart(result.content)]))
    }
    const notShown: Array<{ name: string; reason: string }> = []
    for (const image of message.images ?? []) {
      const withheld = source ? (source.withheld ?? (api ? undefined : NO_IMAGE_API)) : NOT_READ
      const loaded = withheld ? undefined : source?.read.get(image.path)
      if (api && loaded?.ok) {
        // the typings this is built against do not know the part yet; the API takes it among the others
        user.push(api.image(loaded.data, loaded.mimeType) as UserPart)
        pictures += 1
      } else {
        notShown.push({ name: image.name || image.path, reason: withheld ?? (loaded && !loaded.ok ? loaded.reason : NOT_READ) })
      }
    }
    // a picture the model is not shown is named after the words, so it says so instead of guessing
    const text = withNotShown(message.text ?? '', notShown)
    if (text) user.push(new vscode.LanguageModelTextPart(text))
  }
  endUserTurn()
  return { messages, pictures }
}

/**
 * Names of the tools registered in this VS Code (Copilot's built-in ones and those from other
 * extensions). Reported so the app can show what a model could be offered; nothing is invoked.
 */
export function registeredToolNames(): string[] {
  const tools = (vscode.lm as { tools?: readonly vscode.LanguageModelToolInformation[] } | undefined)?.tools
  return Array.isArray(tools) ? tools.map((tool) => tool.name).sort() : []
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
