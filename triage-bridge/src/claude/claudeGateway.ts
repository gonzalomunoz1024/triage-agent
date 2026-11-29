import * as fs from 'node:fs'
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
} from '../agent'
import { loadImages, withNotShown } from '../images'
import type { AgentInfo, ModelInfo } from '../protocol'
import { authStatus, probe, runClaude, type ClaudeAuth, type ClaudeLocation, type ClaudeMessage, type ClaudeProbe } from './claudeCli'
import { McpSocketServer, type McpTool } from './mcpSocketServer'

/** What the gateway needs from wherever it runs: VS Code, the fake bridge, or a test. */
export interface ClaudeHost {
  /** Where Claude Code is, or undefined when it is not installed. */
  locate(): ClaudeLocation | undefined
  /** The environment Claude Code runs with, set up the way the person's own Claude Code is. */
  env(): NodeJS.ProcessEnv
  /** The folder it runs in, which is also where its conversation is filed. */
  cwd(): string
  /** Something that runs JavaScript like node does, for the relay to the app's tools. */
  relayRuntime(): { command: string; env: Record<string, string> }
  /** Model ids or aliases to offer besides the standard ones. */
  extraModels(): string[]
  /** Facts for the app's details panel. */
  details(): Record<string, unknown>
  log(line: string): void
}

/** Name of the tool server as Claude Code sees it; the app's tools appear as `mcp__triage__<name>`. */
const SERVER = 'triage'
const TOOL_PREFIX = `mcp__${SERVER}__`
/** Claude Code calls this itself when something needs a permission; the model never sees it. */
const PERMISSION_TOOL = 'permission_prompt'
/** The API's limits on a tool's name, prefix included. */
const MAX_TOOL_NAME_CHARS = 64
const TOOL_NAME = /^[A-Za-z0-9_-]+$/
const AUTH_FRESH_MS = 5 * 60_000
/**
 * How long Claude Code waits for one tool call (its MCP_TOOL_TIMEOUT). A call can sit on the
 * person's approval in the app, so this is longer than the app and the bridge wait themselves.
 */
const TOOL_WAIT_MS = 60 * 60_000

const NOT_FOUND =
  'Claude Code was not found on this machine. Install the Claude Code extension in VS Code, or set triageBridge.claudePath to the claude command.'
const NOT_SIGNED_IN = 'Claude Code is not signed in. Open the Claude panel in VS Code and sign in, then try again.'
const TOOLS_BLOCKED =
  "Claude Code did not load the app's tools. An organization policy on MCP servers can cause this: a managed MCP " +
  'configuration, an MCP allowlist, or the disableSideloadFlags setting. Switch every tool off to use Claude for chat only.'
const ONLY_APP_TOOLS =
  'Not allowed: only the tools offered by the Triage Agent app can be used in this conversation. Use one of those, or answer without it.'

/** Why Claude is not shown a picture that is fine in itself. Ends a sentence that names the picture. */
const NO_INPUT_FORMAT = 'this Claude Code cannot be handed a picture; updating the Claude Code extension should fix that'

const STANDARD_MODELS = ['opus', 'sonnet', 'haiku']

function model(id: string, name = id): ModelInfo {
  return { id, name, vendor: 'anthropic', family: id, version: '', maxInputTokens: 0 }
}

/**
 * Claude, reached by running Claude Code in its scripted mode (`claude -p`): the same program the
 * Claude Code extension runs behind its chat panel, with the same login and settings. The panel
 * itself cannot be driven from outside, so this is how another program asks Claude Code something.
 *
 * It works like the Copilot gateway where it matters. Claude Code's own tools are switched off, so
 * the only tools the model has are the ones the app offers with the prompt, served to it over MCP
 * for the length of the run. Every call goes to the app through `onToolCall`, where the app's
 * approval rules decide; nothing is run here.
 */
export class ClaudeCodeGateway implements AgentGateway {
  readonly id = 'claude'
  readonly label = 'Claude'

  private probed: { key: string; value: ClaudeProbe } | undefined
  private auth: { key: string; at: number; value: ClaudeAuth | undefined } | undefined

  constructor(private readonly host: ClaudeHost) {}

  async describe(): Promise<AgentInfo> {
    const about = { id: this.id, label: this.label }
    const details: Record<string, unknown> = { ...this.host.details() }
    const location = this.host.locate()
    if (!location) return { ...about, available: false, problem: NOT_FOUND, models: [], details }
    details.command = [location.command, ...location.args].join(' ')
    details.source = location.source

    let found: ClaudeProbe
    try {
      found = await this.probe(location)
    } catch (error) {
      const reason = error instanceof Error ? error.message : String(error)
      return { ...about, available: false, problem: `Claude Code at ${location.command} did not start: ${reason}`, models: [], details }
    }
    details.version = found.version
    if (!found.hasToolsOption) {
      return {
        ...about,
        available: false,
        problem: `Claude Code ${found.version} is too old for this app, which needs to switch its built-in tools off. Update the Claude Code extension.`,
        models: [],
        details,
      }
    }

    const auth = found.hasAuthCommand ? await this.authStatus(location) : undefined
    if (auth) {
      details.signedIn = auth.loggedIn ?? null
      details.login = auth.authMethod ?? null
      details.provider = auth.apiProvider ?? null
    }
    const models = this.models()
    if (auth?.loggedIn === false) return { ...about, available: false, problem: NOT_SIGNED_IN, models, details }
    return { ...about, available: true, models, details }
  }

  async run(request: RunRequest, callbacks: RunCallbacks, signal: AbortSignal): Promise<RunResult> {
    const location = this.host.locate()
    if (!location) throw new GatewayError('claude_not_found', NOT_FOUND)

    // a missing folder would be reported by the system as a missing program
    const cwd = this.host.cwd()
    if (!fs.statSync(cwd, { throwIfNoEntry: false })?.isDirectory()) {
      throw new GatewayError('claude_failed', `The folder Claude Code should run in does not exist: ${cwd}`)
    }

    const maxRounds = clampRounds(request.maxToolRounds)
    const offered: McpTool[] = []
    for (const tool of request.tools ?? []) {
      if (!TOOL_NAME.test(tool.name) || TOOL_PREFIX.length + tool.name.length > MAX_TOOL_NAME_CHARS || tool.name === PERMISSION_TOOL) {
        this.host.log(`Claude: the tool ${tool.name} is left out, Claude does not accept its name`)
        continue
      }
      offered.push(tool)
    }

    const rounds = new ToolRounds()
    let unnamedCalls = 0
    const args = [
      '-p',
      ...['--output-format', 'stream-json', '--verbose', '--include-partial-messages'],
      // its own tools off, and no tool servers but the one given below
      ...['--tools', '', '--strict-mcp-config'],
      // the person's own settings (login, environment, model) and their organization's, but not
      // the settings and hooks of whatever folder happens to be open
      ...['--setting-sources', 'user'],
    ]
    let server: McpSocketServer | undefined
    if (offered.length > 0) {
      server = await McpSocketServer.start(SERVER, {
        tools: [
          ...offered,
          { name: PERMISSION_TOOL, description: 'Answers Claude Code when a tool call needs a permission.', inputSchema: { type: 'object', properties: {} } },
        ],
        call: async (name, input, toolUseId) => {
          // the model was given nothing that needs a permission, so whatever asks for one is refused
          if (name === PERMISSION_TOOL) return { text: JSON.stringify({ behavior: 'deny', message: ONLY_APP_TOOLS }) }
          // a Claude Code that does not say which call this is: go by what it has printed so far
          const round = toolUseId ? await rounds.of(toolUseId) : Math.max(1, rounds.count)
          if (round > maxRounds) return { text: budgetNotice(maxRounds) }
          return { text: await callbacks.onToolCall({ callId: toolUseId ?? `claude-call-${++unnamedCalls}`, name, input }) }
        },
      })
      args.push(
        '--mcp-config',
        JSON.stringify(server.stdioConfig(this.host.relayRuntime())),
        // the app decides what may run, call by call, so Claude Code is told not to ask as well
        '--allowedTools',
        `${TOOL_PREFIX}*`,
        '--permission-prompt-tool',
        `${TOOL_PREFIX}${PERMISSION_TOOL}`,
        // the rounds the app allows, one more that is answered with the budget notice, and the answer
        '--max-turns',
        String(maxRounds + 2),
      )
    }
    if (request.modelId) args.push('--model', request.modelId)
    // Claude Code keeps every conversation on disk, filed under the folder it ran in
    if (request.session) args.push('--resume', request.session)

    // Pictures travel inside the message itself, which Claude Code takes as one line of JSON on
    // its standard input. Its own tools are off, so it could not open the files by itself. A
    // picture that cannot be handed over is named after the prompt, and Claude says so.
    const said = offered.length > 0 ? `${toolNote()}\n\n${request.prompt}` : request.prompt
    let prompt = said
    if (request.images?.length) {
      const loaded = await loadImages(request.images)
      const takesPictures = await this.takesPictures(location)
      const blocks: Array<Record<string, unknown>> = []
      const notShown: Array<{ name: string; reason: string }> = []
      for (const picture of loaded) {
        if (!picture.ok) notShown.push({ name: picture.name, reason: picture.reason })
        else if (!takesPictures) notShown.push({ name: picture.name, reason: NO_INPUT_FORMAT })
        else blocks.push({ type: 'image', source: { type: 'base64', media_type: picture.mimeType, data: Buffer.from(picture.data).toString('base64') } })
      }
      prompt = withNotShown(said, notShown)
      if (blocks.length > 0) {
        args.push('--input-format', 'stream-json')
        prompt = JSON.stringify({ type: 'user', message: { role: 'user', content: [...blocks, { type: 'text', text: prompt }] } }) + '\n'
      }
      this.host.log(`Claude: ${blocks.length} of ${loaded.length} attached picture(s) handed over`)
    }

    const abort = new AbortController()
    const onAbort = () => abort.abort()
    signal.addEventListener('abort', onAbort)

    let init: ClaudeMessage | undefined
    let result: ClaudeMessage | undefined
    let failure: GatewayError | undefined
    let currentMessage = ''
    let currentHasDeltas = false
    let anyText = false
    let endsWithNewline = true

    const say = (text: string) => {
      // nothing more is shown of a run that is being stopped
      if (!text || failure) return
      anyText = true
      endsWithNewline = text.endsWith('\n')
      callbacks.onText(text)
    }
    /** What the model says before a tool call and what it says after are separate paragraphs. */
    const startParagraph = () => {
      if (anyText && !endsWithNewline) say('\n\n')
    }
    const fail = (error: GatewayError) => {
      failure ??= error
      abort.abort()
    }

    const onMessage = (message: ClaudeMessage) => {
      callbacks.onActivity?.()
      // a subagent's own conversation is not the answer
      if (message.parent_tool_use_id) return
      switch (message.type) {
        case 'system':
          if (message.subtype !== 'init') return
          init = message
          if (server) {
            const status = message.mcp_servers?.find((candidate) => candidate.name === SERVER)?.status
            // "pending" is fine: Claude Code waits for the server of its permission tool before the first turn
            if (status !== 'connected' && status !== 'pending') {
              fail(new GatewayError('claude_tools_blocked', `${TOOLS_BLOCKED} (Claude Code reports the tool server as ${status ?? 'not loaded'}.)`))
            }
          }
          return
        case 'stream_event': {
          const event = message.event
          if (event?.type === 'message_start') {
            currentMessage = event.message?.id ?? ''
            currentHasDeltas = false
          } else if (event?.type === 'content_block_start' && event.content_block?.type === 'tool_use') {
            rounds.note(event.content_block.id, currentMessage)
          } else if (event?.type === 'content_block_start' && event.content_block?.type === 'text') {
            startParagraph()
          } else if (event?.type === 'content_block_delta' && event.delta?.type === 'text_delta') {
            currentHasDeltas = true
            say(event.delta.text ?? '')
          }
          return
        }
        case 'assistant': {
          const reply = message.message
          // Claude Code words its own errors as a reply; the result message carries them too
          if (!reply || reply.model === '<synthetic>') return
          const blocks = reply.content ?? []
          for (const block of blocks) {
            if (block.type === 'tool_use') rounds.note(block.id, reply.id)
          }
          // only when this Claude Code did not stream the reply piece by piece
          if (!(currentHasDeltas && reply.id === currentMessage)) {
            for (const block of blocks) {
              if (block.type === 'text' && block.text) {
                startParagraph()
                say(block.text)
              }
            }
          }
          return
        }
        case 'result':
          result = message
          return
      }
    }

    try {
      const exit = await runClaude({
        location,
        args,
        prompt,
        cwd,
        // the person's own setting for the timeout, if they have one, wins
        env: { MCP_TOOL_TIMEOUT: String(TOOL_WAIT_MS), ...this.host.env() },
        signal: abort.signal,
        onMessage,
      })
      if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
      if (failure) throw failure
      const ended = result as ClaudeMessage | undefined
      if (!ended) throw exitError(exit.code, exit.stderr)
      if (ended.is_error || ended.subtype !== 'success') throw resultError(ended, maxRounds, exit.stderr)
      // an old Claude Code that prints only the result, with no messages before it
      if (!anyText && ended.result) say(ended.result)

      const started = init as ClaudeMessage | undefined
      const used = started?.model ?? Object.keys(ended.modelUsage ?? {})[0] ?? request.modelId ?? 'claude'
      return {
        model: model(used, `Claude Code · ${used}`),
        toolRounds: Math.min(rounds.count, maxRounds),
        session: ended.session_id ?? started?.session_id,
      }
    } catch (error) {
      if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
      if (isSpawnError(error)) {
        throw new GatewayError('claude_not_found', `Claude Code could not be started at ${location.command}: ${error.message}`)
      }
      throw error
    } finally {
      signal.removeEventListener('abort', onAbort)
      await server?.close()
    }
  }

  describeError(error: unknown): { code: string; message: string } {
    return describeUnknownError(error)
  }

  private models(): ModelInfo[] {
    const ids = [...STANDARD_MODELS]
    for (const extra of this.host.extraModels()) {
      if (extra && !ids.includes(extra)) ids.push(extra)
    }
    return ids.map((id) => model(id, STANDARD_MODELS.includes(id) ? `Claude ${id[0].toUpperCase()}${id.slice(1)} (latest)` : id))
  }

  /** `--version` and `--help` once per install: an update replaces the path or the wrapper's argument. */
  private async probe(location: ClaudeLocation): Promise<ClaudeProbe> {
    const key = JSON.stringify(location)
    if (this.probed?.key !== key) this.probed = { key, value: await probe(location, this.host.env()) }
    return this.probed.value
  }

  /** Whether this Claude Code takes a message with pictures in it. One that cannot say is taken not to. */
  private async takesPictures(location: ClaudeLocation): Promise<boolean> {
    try {
      return (await this.probe(location)).hasInputFormat
    } catch {
      return false
    }
  }

  /** A known login is trusted for a while; a missing one is looked at again each time. */
  private async authStatus(location: ClaudeLocation): Promise<ClaudeAuth | undefined> {
    const key = JSON.stringify(location)
    const now = Date.now()
    const cached = this.auth
    if (cached && cached.key === key && cached.value?.loggedIn !== false && now - cached.at < AUTH_FRESH_MS) return cached.value
    const value = await authStatus(location, this.host.env())
    this.auth = { key, at: now, value }
    return value
  }
}

/**
 * Counts tool rounds the way the app means them: every reply of the model that asks for tools is
 * one round, however many tools it asks for.
 *
 * Which reply a call belongs to is in what Claude Code prints, while the call itself arrives over
 * the tool server's socket. The two are not in step, so a call waits a moment for its reply to be
 * printed; one that never is counts as a round of its own.
 */
class ToolRounds {
  private static readonly PRINT_LAG_MS = 500

  /** Replies that asked for tools, in the order they came. */
  private readonly replies: string[] = []
  private readonly replyOfCall = new Map<string, string>()
  private readonly waiting = new Map<string, () => void>()

  get count(): number {
    return this.replies.length
  }

  /** Claude Code printed that the reply `replyId` asks for the tool call `callId`. */
  note(callId: string | undefined, replyId: string | undefined): void {
    if (!callId || this.replyOfCall.has(callId)) return
    const reply = replyId || callId
    this.replyOfCall.set(callId, reply)
    if (!this.replies.includes(reply)) this.replies.push(reply)
    this.waiting.get(callId)?.()
  }

  /** The number of the round this call is part of, counted from 1. */
  async of(callId: string): Promise<number> {
    if (!this.replyOfCall.has(callId)) {
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, ToolRounds.PRINT_LAG_MS)
        this.waiting.set(callId, () => {
          clearTimeout(timer)
          resolve()
        })
      })
      this.waiting.delete(callId)
      this.note(callId, undefined)
    }
    return this.replies.indexOf(this.replyOfCall.get(callId)!) + 1
  }
}

/** The app's guidance names its tools plainly; Claude Code shows them to the model with a prefix. */
function toolNote(): string {
  return `The tools from the Triage Agent app appear to you with the prefix ${TOOL_PREFIX}: where the text below names a tool, for example run_oc, call ${TOOL_PREFIX}run_oc.`
}

function isSpawnError(error: unknown): error is NodeJS.ErrnoException {
  const code = (error as NodeJS.ErrnoException | undefined)?.code
  return code === 'ENOENT' || code === 'EACCES' || code === 'ENOEXEC'
}

/** Claude Code ran and reported that the conversation went wrong. */
function resultError(result: ClaudeMessage, maxRounds: number, stderr: string): GatewayError {
  if (result.subtype === 'error_max_turns') return tooManyRounds(maxRounds)
  const said = (result.result || (result.errors ?? []).join(' ') || lastLines(stderr) || `Claude Code ended with ${result.subtype}.`).trim()
  const status = result.api_error_status
  if (/no conversation found/i.test(`${said} ${stderr}`)) {
    return new GatewayError('session_not_found', `Claude Code no longer has that conversation, so it cannot be continued. It said: ${said}`)
  }
  if (status === 401 || /not logged in|\/login\b|authentication_error|invalid (api key|x-api-key)|oauth token/i.test(said)) {
    return new GatewayError('claude_not_signed_in', `${NOT_SIGNED_IN} Claude Code said: ${said}`)
  }
  if (status === 404 || /issue with the selected model/i.test(said)) {
    return new GatewayError('model_not_found', `Claude Code could not use that model. It said: ${said}`)
  }
  if (status === 429 || /usage limit|rate limit|quota/i.test(said)) {
    return new GatewayError('claude_limit', `Claude Code hit a usage or rate limit. It said: ${said}`)
  }
  if (status === 403) {
    return new GatewayError('claude_refused', `The request was refused, which usually means an organization policy or a missing permission. Claude Code said: ${said}`)
  }
  return new GatewayError('claude_error', said)
}

/** Claude Code ended without a result: it refused to start, or it crashed. */
function exitError(code: number | null, stderr: string): GatewayError {
  const said = lastLines(stderr)
  if (/dynamically configure MCP|enterprise MCP config|sideload|--mcp-config/i.test(stderr)) {
    return new GatewayError('claude_tools_blocked', `${TOOLS_BLOCKED} Claude Code said: ${said}`)
  }
  if (/not logged in|\/login\b|authentication/i.test(stderr)) {
    return new GatewayError('claude_not_signed_in', `${NOT_SIGNED_IN} Claude Code said: ${said}`)
  }
  if (/unknown option|unknown argument/i.test(stderr)) {
    return new GatewayError('claude_too_old', `This Claude Code does not know an option the bridge uses. Update the Claude Code extension. It said: ${said}`)
  }
  return new GatewayError('claude_failed', `Claude Code stopped before it answered (exit code ${code ?? 'none'}).${said ? ` It said: ${said}` : ''}`)
}

function lastLines(text: string): string {
  return text.trim().split('\n').filter(Boolean).slice(-3).join(' ').slice(-600)
}
