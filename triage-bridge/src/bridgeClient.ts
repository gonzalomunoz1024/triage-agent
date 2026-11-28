import { randomBytes } from 'node:crypto'
import * as fs from 'node:fs/promises'
import * as os from 'node:os'
import * as path from 'node:path'
import WebSocket from 'ws'
import type { LmGateway } from './lm'
import {
  PROTOCOL_VERSION,
  type AppToBridge,
  type BridgeToApp,
  type InvokeToolMessage,
  type PromptMessage,
} from './protocol'
import { appProofMatches, clientProof, SealedChannel, sessionKey } from './sealedChannel'
import type { ToolHost } from './toolHost'

export type BridgeState =
  | { kind: 'stopped' }
  | { kind: 'connecting' }
  | { kind: 'connected'; url: string }
  | { kind: 'offline'; reason: string }

export interface BridgeClientOptions {
  /** Read on every attempt, so a settings change applies on the next reconnect. */
  serverUrl: () => string
  gateway: LmGateway
  /** Versions and feature flags sent in the hello message. */
  environment: () => Record<string, unknown>
  log: (line: string) => void
  onState: (state: BridgeState) => void
  /** Called when a prompt from the app fails, so the host can prompt the user (for example to grant consent). */
  onRunError?: (code: string, message: string) => void
  /** Defaults to ~/.triage-agent/bridge-token, written by the app on first start. */
  tokenFile?: string
  /** The tools this bridge can run for the app. Without one, the bridge only relays prompts. */
  toolHost?: ToolHost
}

interface ActiveRun {
  abort: AbortController
  pendingTools: Map<string, { resolve: (content: string) => void; timer: NodeJS.Timeout }>
}

const RETRY_MIN_MS = 1_000
const RETRY_MAX_MS = 15_000
const HEARTBEAT_MS = 25_000
// a tool call can wait on the person's approval in the app, so this is long; a cancelled run or a
// dropped connection ends the wait at once
const TOOL_TIMEOUT_MS = 45 * 60_000
const TOOLS_REFRESH_MS = 30_000
/** How long the app has to prove it holds the pairing token before the bridge hangs up. */
const WELCOME_TIMEOUT_MS = 5_000

export const DEFAULT_TOKEN_FILE = path.join(os.homedir(), '.triage-agent', 'bridge-token')

/**
 * Keeps one WebSocket open to the Triage Agent app and relays prompts to the language model.
 * Has no dependency on the VS Code API, so the same code runs in the fake bridge and in tests.
 */
export class BridgeClient {
  private socket: WebSocket | undefined
  private state: BridgeState = { kind: 'stopped' }
  private stopped = true
  private attempt = 0
  private retryTimer: NodeJS.Timeout | undefined
  private heartbeat: NodeJS.Timeout | undefined
  private lastError: string | undefined
  private lastLogged = ''
  private readonly runs = new Map<string, ActiveRun>()
  /**
   * Set once the app has proved it holds the pairing token. Until then nothing is sent to it and
   * nothing it sends is acted on; after that every frame goes through this channel.
   */
  private channel: SealedChannel | undefined
  private welcomeTimer: NodeJS.Timeout | undefined
  private lastToolsSent = ''
  private toolsTimer: NodeJS.Timeout | undefined

  constructor(private readonly options: BridgeClientOptions) {}

  get currentState(): BridgeState {
    return this.state
  }

  start(): void {
    if (!this.stopped) return
    this.stopped = false
    this.attempt = 0
    void this.connect()
  }

  stop(): void {
    this.stopped = true
    this.clearTimers()
    this.closeSocket()
    this.setState({ kind: 'stopped' })
  }

  /** Drops the current connection (if any) and dials again straight away. */
  reconnectNow(): void {
    this.stopped = false
    this.attempt = 0
    this.clearTimers()
    this.closeSocket()
    void this.connect()
  }

  /** Re-reads the model list and tells the app; called when Copilot's models change. */
  async sendModels(): Promise<void> {
    if (this.state.kind !== 'connected') return
    this.send({ type: 'models', models: await this.safeListModels() })
  }

  /** Tells the app which tools this window can run. Skipped when nothing changed, unless forced. */
  async sendTools(force = false): Promise<void> {
    const host = this.options.toolHost
    if (!host || this.state.kind !== 'connected') return
    let tools
    try {
      tools = await host.list()
    } catch (error) {
      this.options.log(`Could not list tools: ${errorText(error)}`)
      return
    }
    const serialised = JSON.stringify(tools)
    if (!force && serialised === this.lastToolsSent) return
    this.lastToolsSent = serialised
    this.options.log(`Tools offered to the app: ${tools.length}`)
    this.send({ type: 'tools', tools })
  }

  private async connect(): Promise<void> {
    if (this.stopped) return
    this.setState({ kind: 'connecting' })

    const tokenFile = this.options.tokenFile ?? DEFAULT_TOKEN_FILE
    let token: string
    try {
      token = (await fs.readFile(tokenFile, 'utf8')).trim()
    } catch {
      this.scheduleRetry(`Triage Agent app not started yet (no pairing token at ${tokenFile})`)
      return
    }
    if (this.stopped) return

    const url = this.options.serverUrl()
    // the token itself never leaves this process: the app gets a proof, and must answer with one
    const nonce = randomBytes(32).toString('hex')
    let socket: WebSocket
    try {
      socket = new WebSocket(url, {
        headers: { 'X-Triage-Nonce': nonce, 'X-Triage-Proof': clientProof(token, nonce) },
        handshakeTimeout: 5_000,
      })
    } catch (error) {
      this.scheduleRetry(`Invalid app address ${url}: ${errorText(error)}`)
      return
    }
    this.socket = socket
    this.lastError = undefined

    const hangUp = (reason: string) => {
      this.lastError = reason
      socket.terminate()
    }

    socket.on('open', () => {
      if (socket !== this.socket) return
      // connected only once the other end has shown it is the app; see the first message below
      this.welcomeTimer = setTimeout(
        () => hangUp(`Whatever answers at ${url} did not prove it is the Triage Agent app. Update the app, or check that nothing else uses that port.`),
        WELCOME_TIMEOUT_MS,
      )
    })

    socket.on('message', (data) => {
      if (socket !== this.socket) return
      if (!this.channel) {
        // the first frame must be the app's welcome, in the clear
        let welcome: { type?: unknown; nonce?: unknown; proof?: unknown }
        try {
          welcome = JSON.parse(data.toString()) as typeof welcome
        } catch {
          welcome = {}
        }
        if (
          welcome.type !== 'welcome' ||
          typeof welcome.nonce !== 'string' ||
          typeof welcome.proof !== 'string' ||
          !appProofMatches(token, nonce, welcome.nonce, welcome.proof)
        ) {
          hangUp(`Whatever answers at ${url} does not hold the pairing token, so it is not your Triage Agent app. Nothing was sent to it.`)
          return
        }
        if (this.welcomeTimer) clearTimeout(this.welcomeTimer)
        this.channel = SealedChannel.forBridge(sessionKey(token, nonce, welcome.nonce))
        this.attempt = 0
        this.setState({ kind: 'connected', url })
        this.startHeartbeat(socket)
        void this.sendHello()
        return
      }
      let message: AppToBridge
      try {
        message = JSON.parse(this.channel.open(data.toString())) as AppToBridge
      } catch {
        hangUp('A message that did not come from the Triage Agent app arrived on the connection, so it was closed.')
        return
      }
      this.onMessage(message)
    })

    socket.on('error', (error) => {
      this.lastError = describeSocketError(error, url)
    })

    socket.on('close', () => {
      if (socket !== this.socket) return
      this.socket = undefined
      this.channel = undefined
      if (this.welcomeTimer) clearTimeout(this.welcomeTimer)
      this.stopHeartbeat()
      this.abortAllRuns()
      if (!this.stopped) this.scheduleRetry(this.lastError ?? 'The app closed the connection')
    })
  }

  private async sendHello(): Promise<void> {
    this.lastToolsSent = ''
    this.send({
      type: 'hello',
      protocol: PROTOCOL_VERSION,
      environment: this.options.environment(),
      models: await this.safeListModels(),
    })
    await this.sendTools(true)
    // extensions and MCP servers register tools as they start, so look again now and then
    if (this.options.toolHost && !this.toolsTimer) {
      this.toolsTimer = setInterval(() => void this.sendTools(), TOOLS_REFRESH_MS)
      this.toolsTimer.unref?.()
    }
  }

  private async invokeTool(message: InvokeToolMessage): Promise<void> {
    const { id, callId, name } = message
    const reply = (content: string, failed: boolean) => this.send({ type: 'tool_output', id, callId, content, failed })
    const host = this.options.toolHost
    const run = this.runs.get(id)
    if (!host) return reply('This bridge cannot run tools.', true)
    if (!run) return reply('The prompt this tool call belongs to is no longer running.', true)
    this.options.log(`Prompt ${id}: running tool ${name} for the app`)
    try {
      const result = await host.invoke(name, message.input, run.abort.signal)
      this.options.log(`Prompt ${id}: tool ${name} ${result.failed ? 'failed' : 'finished'}`)
      reply(result.content, result.failed)
    } catch (error) {
      reply(`Tool ${name} failed: ${errorText(error)}`, true)
    }
  }

  private async safeListModels() {
    try {
      return await this.options.gateway.listModels()
    } catch (error) {
      this.options.log(`Could not list models: ${errorText(error)}`)
      return []
    }
  }

  private onMessage(message: AppToBridge): void {
    switch (message.type) {
      case 'prompt':
        void this.runPrompt(message)
        break
      case 'tool_result': {
        const pending = this.runs.get(message.id)?.pendingTools.get(message.callId)
        if (pending) {
          clearTimeout(pending.timer)
          this.runs.get(message.id)?.pendingTools.delete(message.callId)
          pending.resolve(message.content)
        }
        break
      }
      case 'cancel':
        this.runs.get(message.id)?.abort.abort()
        break
      case 'list_models':
        void this.sendModels()
        break
      case 'list_tools':
        void this.sendTools(true)
        break
      case 'invoke_tool':
        void this.invokeTool(message)
        break
      default:
        this.options.log(`Ignored an unknown message type from the app`)
    }
  }

  private async runPrompt(message: PromptMessage): Promise<void> {
    const { id } = message
    const run: ActiveRun = { abort: new AbortController(), pendingTools: new Map() }
    this.runs.set(id, run)
    const toolCount = message.tools?.length ?? 0
    this.options.log(
      `Prompt ${id}: ${message.prompt.length} characters, ${toolCount} tool(s) offered`,
    )

    try {
      const result = await this.options.gateway.run(
        {
          prompt: message.prompt,
          modelId: message.modelId,
          tools: message.tools,
          maxToolRounds: message.maxToolRounds,
        },
        {
          onText: (text) => this.send({ type: 'chunk', id, text }),
          onToolCall: (call) =>
            new Promise<string>((resolve) => {
              const timer = setTimeout(() => {
                run.pendingTools.delete(call.callId)
                resolve(`Tool ${call.name} timed out in the Triage Agent app.`)
              }, TOOL_TIMEOUT_MS)
              run.pendingTools.set(call.callId, { resolve, timer })
              this.options.log(`Prompt ${id}: model called tool ${call.name}`)
              this.send({ type: 'tool_call', id, ...call })
            }),
        },
        run.abort.signal,
      )
      this.options.log(`Prompt ${id}: done with ${result.model.name}`)
      this.send({ type: 'done', id, model: result.model, toolRounds: result.toolRounds })
    } catch (error) {
      const described = run.abort.signal.aborted
        ? { code: 'cancelled', message: 'The request was cancelled.' }
        : this.options.gateway.describeError(error)
      this.options.log(`Prompt ${id}: failed (${described.code}) ${described.message}`)
      this.send({ type: 'error', id, ...described })
      if (described.code !== 'cancelled') this.options.onRunError?.(described.code, described.message)
    } finally {
      for (const pending of run.pendingTools.values()) clearTimeout(pending.timer)
      this.runs.delete(id)
    }
  }

  private send(message: BridgeToApp): void {
    const socket = this.socket
    const channel = this.channel
    // without a channel the other end is unproven, and it is told nothing
    if (socket && channel && socket.readyState === WebSocket.OPEN) socket.send(channel.seal(JSON.stringify(message)))
  }

  private abortAllRuns(): void {
    for (const run of this.runs.values()) run.abort.abort()
  }

  private startHeartbeat(socket: WebSocket): void {
    let alive = true
    socket.on('pong', () => {
      alive = true
    })
    this.heartbeat = setInterval(() => {
      if (!alive) {
        this.lastError = 'The app stopped responding'
        socket.terminate()
        return
      }
      alive = false
      socket.ping()
    }, HEARTBEAT_MS)
  }

  private stopHeartbeat(): void {
    if (this.heartbeat) clearInterval(this.heartbeat)
    this.heartbeat = undefined
  }

  private scheduleRetry(reason: string): void {
    this.setState({ kind: 'offline', reason })
    if (this.stopped) return
    const delay = Math.min(RETRY_MAX_MS, RETRY_MIN_MS * 2 ** Math.min(this.attempt, 4))
    this.attempt += 1
    this.retryTimer = setTimeout(() => void this.connect(), delay)
  }

  private clearTimers(): void {
    if (this.retryTimer) clearTimeout(this.retryTimer)
    this.retryTimer = undefined
    if (this.toolsTimer) clearInterval(this.toolsTimer)
    this.toolsTimer = undefined
    this.stopHeartbeat()
  }

  private closeSocket(): void {
    const socket = this.socket
    this.socket = undefined
    this.channel = undefined
    if (this.welcomeTimer) clearTimeout(this.welcomeTimer)
    this.abortAllRuns()
    if (socket) {
      socket.removeAllListeners()
      socket.on('error', () => undefined)
      socket.terminate()
    }
  }

  private setState(next: BridgeState): void {
    this.state = next
    // log only real transitions, so a stopped app does not fill the log with retries
    if (next.kind !== 'connecting') {
      const detail =
        next.kind === 'connected' ? ` to ${next.url}` : next.kind === 'offline' ? `: ${next.reason}` : ''
      const line = `Bridge ${next.kind}${detail}`
      if (line !== this.lastLogged) {
        this.lastLogged = line
        this.options.log(line)
      }
    }
    this.options.onState(next)
  }
}

function errorText(error: unknown): string {
  return error instanceof Error ? error.message : String(error)
}

function describeSocketError(error: Error, url: string): string {
  const code = (error as NodeJS.ErrnoException).code
  if (code === 'ECONNREFUSED') return `Triage Agent app is not running at ${url}`
  if (/\b401\b/.test(error.message)) {
    return 'The app rejected the pairing. The app and VS Code must run as the same macOS user, and the app must be the version this extension came with.'
  }
  if (/\b403\b/.test(error.message)) return 'The app refused the connection (403)'
  return `Could not reach the app at ${url}: ${error.message}`
}
