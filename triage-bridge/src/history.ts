/**
 * Keeps a conversation within what a model can read. The same rules as the app's Transcript.fit,
 * which trims a session between prompts; this trims one that grows while a prompt is running.
 */
import { IMAGE_CHARS } from './images'
import type { HistoryMessage } from './protocol'

/** The newest messages are never touched: they are what the model is working from. */
const KEEP_RECENT = 6
const SHORTENED_RESULT_CHARS = 1200
export const DROPPED = '[This older output was dropped to save space. Run the command again if you need it.]'
const CHARS_PER_TOKEN = 3
const SMALLEST_BUDGET = 20_000

/** Roughly how much of a model's input the messages take, in characters. */
export function sizeOf(messages: HistoryMessage[]): number {
  let size = 0
  for (const message of messages) {
    size += message.text?.length ?? 0
    for (const call of message.calls ?? []) size += call.name.length + JSON.stringify(call.input ?? {}).length + 20
    for (const result of message.results ?? []) size += result.content.length + 20
    size += (message.images?.length ?? 0) * IMAGE_CHARS
  }
  return size
}

/** What takes the place of a picture that was left out of an older message. */
export function leftOutLine(name: string): string {
  return `[The picture ${name} is no longer shown to you, to save space. What was said about it is still here.]`
}

/** The same message without its pictures. What it says still names them, and now says they are gone. */
function withoutImages(message: HistoryMessage): HistoryMessage {
  if (!message.images?.length) return message
  const { images, ...rest } = message
  const lines = images.map((image) => leftOutLine(image.name || image.path)).join('\n')
  return { ...rest, text: rest.text ? `${rest.text}\n\n${lines}` : lines }
}

const plainUser = (message: HistoryMessage) => message.role === 'user' && !message.results?.length

/**
 * The same conversation in at most `budget` characters, as far as that can be done without losing
 * what the person said. Old tool output goes first: shortened, then dropped. After that the
 * pictures of older messages are left out, then the oldest rounds of tool use. The first message,
 * what the person said and the last few messages are kept whole.
 */
export function fitHistory(messages: HistoryMessage[], budget: number): HistoryMessage[] {
  const fitted = [...messages]
  const old = Math.max(0, fitted.length - KEEP_RECENT)
  for (let pass = 0; pass < 2 && sizeOf(fitted) > budget; pass++) {
    for (let i = 0; i < old && sizeOf(fitted) > budget; i++) {
      const message = fitted[i]
      if (!message.results?.length) continue
      fitted[i] = {
        ...message,
        results: message.results.map((result) => ({
          ...result,
          content: pass === 1 ? DROPPED : shorten(result.content),
        })),
      }
    }
  }
  // then the pictures of older messages, oldest first: what was said about them stays
  for (let i = 0; i < old && sizeOf(fitted) > budget; i++) fitted[i] = withoutImages(fitted[i])
  // still too long: leave out whole rounds, oldest first, never the opening message
  let index = 1
  while (sizeOf(fitted) > budget && index < fitted.length - KEEP_RECENT) {
    const message = fitted[index]
    if (plainUser(message)) {
      index += 1
      continue
    }
    fitted.splice(index, 1)
    if (message.calls?.length && fitted[index]?.results?.length) fitted.splice(index, 1)
  }
  return fitted
}

function shorten(content: string): string {
  if (content.length <= SHORTENED_RESULT_CHARS) return content
  return `${content.slice(0, SHORTENED_RESULT_CHARS)}\n[… ${content.length - SHORTENED_RESULT_CHARS} more characters of this older output were cut to save space]`
}

/**
 * How many characters of conversation fit a model that reads `maxInputTokens`, leaving room for
 * the tool definitions sent with every request and for the reply.
 */
export function conversationBudget(maxInputTokens: number, toolDefinitionChars: number): number {
  if (!Number.isFinite(maxInputTokens) || maxInputTokens <= 0) return Number.POSITIVE_INFINITY
  return Math.max(SMALLEST_BUDGET, Math.floor(maxInputTokens * CHARS_PER_TOKEN * 0.75) - toolDefinitionChars)
}
