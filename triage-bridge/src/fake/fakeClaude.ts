/**
 * A stand-in for the Claude Code command, for testing the Claude path without Claude.
 *
 * It takes the options Triage Bridge passes, prints the same stream-json lines, and is a real MCP
 * client: it starts the tool server it is given and calls the app's tools through it. Only the
 * model is fake, and it follows the same script as the fake Copilot.
 *
 *   node dist/fake-claude.js -p --output-format stream-json … < prompt
 *
 * FAKE_CLAUDE_MODE makes it misbehave the way a real install can:
 *   signed-out       nobody is logged in
 *   mcp-blocked      an organization policy refuses --mcp-config
 *   mcp-failed       the tool server does not load, and the run goes on without tools
 *   old              a version from before --tools
 *   no-input-format  a version from before --input-format, which cannot be handed a picture
 */
import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { imageTypeOf } from '../images'
import { notShownIn, pictureReport, pieces, scriptedRun, withPictureReport, type NotShown } from './script'

const VERSION = '9.9.9-fake'
const MODE = process.env.FAKE_CLAUDE_MODE ?? ''
const KNOWN_MODELS = ['opus', 'sonnet', 'haiku', 'fable']
/** This install knows `--input-format`: a prompt can be a message with pictures in it. */
const TAKES_MESSAGES = MODE !== 'old' && MODE !== 'no-input-format'
const MCP_TIMEOUT_MS = 10_000

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

function print(message: Record<string, unknown>): void {
  process.stdout.write(JSON.stringify(message) + '\n')
}

// ── options ──────────────────────────────────────────────────────────────────────

const WITH_VALUE = new Set([
  '--output-format',
  '--input-format',
  '--tools',
  '--setting-sources',
  '--mcp-config',
  '--allowedTools',
  '--permission-prompt-tool',
  '--max-turns',
  '--model',
  '--resume',
])
const FLAGS = new Set(['-p', '--print', '--verbose', '--include-partial-messages', '--strict-mcp-config'])

function parseOptions(argv: string[]): Map<string, string> {
  const options = new Map<string, string>()
  for (let at = 0; at < argv.length; at++) {
    const name = argv[at]
    if (name === '--input-format' && !TAKES_MESSAGES) {
      // a Claude Code from before the option refuses to start, as it would for any option it does not know
      process.stderr.write(`error: unknown option '${name}'\n`)
      process.exit(1)
    }
    if (WITH_VALUE.has(name)) {
      options.set(name, argv[++at] ?? '')
    } else if (FLAGS.has(name)) {
      options.set(name, '')
    } else {
      process.stderr.write(`error: unknown option '${name}'\n`)
      process.exit(1)
    }
  }
  return options
}

// ── the MCP client ───────────────────────────────────────────────────────────────

interface StdioServer {
  command: string
  args?: string[]
  env?: Record<string, string>
}

class McpClient {
  private nextId = 0
  private buffer = ''
  private readonly waiting = new Map<number, { resolve: (result: Record<string, unknown>) => void; reject: (error: Error) => void }>()

  private constructor(private readonly child: ChildProcessWithoutNullStreams) {
    child.stdout.setEncoding('utf8')
    child.stdout.on('data', (chunk: string) => {
      this.buffer += chunk
      for (let end = this.buffer.indexOf('\n'); end >= 0; end = this.buffer.indexOf('\n')) {
        const line = this.buffer.slice(0, end).trim()
        this.buffer = this.buffer.slice(end + 1)
        if (line) this.receive(line)
      }
    })
    const lost = (reason: string) => {
      for (const { reject } of this.waiting.values()) reject(new Error(reason))
      this.waiting.clear()
    }
    child.on('error', (error) => lost(error.message))
    child.on('close', () => lost('the tool server went away'))
    child.stdin.on('error', () => undefined)
  }

  static async connect(server: StdioServer): Promise<McpClient> {
    const child = spawn(server.command, server.args ?? [], { env: { ...process.env, ...server.env }, stdio: ['pipe', 'pipe', 'pipe'] })
    const client = new McpClient(child)
    await client.request('initialize', { protocolVersion: '2025-11-25', capabilities: {}, clientInfo: { name: 'claude-code', version: VERSION } }, MCP_TIMEOUT_MS)
    client.send({ method: 'notifications/initialized' })
    return client
  }

  async tools(): Promise<string[]> {
    const listed = await this.request('tools/list', {}, MCP_TIMEOUT_MS)
    return ((listed.tools as Array<{ name: string }> | undefined) ?? []).map((tool) => tool.name)
  }

  /** Waits as long as the tool takes: a call can sit on the person's approval in the app. */
  async call(name: string, input: Record<string, unknown>, toolUseId: string): Promise<string> {
    const result = await this.request('tools/call', { name, arguments: input, _meta: { 'claudecode/toolUseId': toolUseId } })
    return ((result.content as Array<{ type: string; text?: string }> | undefined) ?? []).map((block) => block.text ?? '').join('')
  }

  close(): void {
    this.child.stdin.end()
    this.child.kill()
  }

  private request(method: string, params: Record<string, unknown>, timeoutMs?: number): Promise<Record<string, unknown>> {
    const id = ++this.nextId
    return new Promise((resolve, reject) => {
      const timer = timeoutMs ? setTimeout(() => reject(new Error(`no answer to ${method}`)), timeoutMs) : undefined
      const settle = <T>(then: (value: T) => void) => (value: T) => {
        if (timer) clearTimeout(timer)
        this.waiting.delete(id)
        then(value)
      }
      this.waiting.set(id, { resolve: settle(resolve), reject: settle(reject) })
      this.send({ id, method, params })
    })
  }

  private send(message: Record<string, unknown>): void {
    this.child.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n')
  }

  private receive(line: string): void {
    let message: { id?: number; result?: Record<string, unknown>; error?: { message?: string } }
    try {
      message = JSON.parse(line)
    } catch {
      return
    }
    const waiting = typeof message.id === 'number' ? this.waiting.get(message.id) : undefined
    if (!waiting) return
    if (message.error) waiting.reject(new Error(message.error.message ?? 'the tool server refused'))
    else waiting.resolve(message.result ?? {})
  }
}

// ── one scripted conversation ────────────────────────────────────────────────────

/** What was said to it: the words, and the pictures that came inside the message. */
interface Said {
  prompt: string
  /** The kind of each picture that arrived whole, for example `image/png`. */
  shown: string[]
  notShown: NotShown[]
}

interface ContentBlock {
  type?: string
  text?: string
  source?: { type?: string; media_type?: string; data?: string }
}

/**
 * Reads standard input the way the real command does: as the prompt itself, or, with
 * `--input-format stream-json`, as lines of JSON of which each is a message from the user. A
 * picture is looked at, not taken on trust: its bytes have to be what its media type says.
 */
async function readSaid(options: Map<string, string>): Promise<Said> {
  let input = ''
  process.stdin.setEncoding('utf8')
  for await (const chunk of process.stdin) input += chunk
  if (options.get('--input-format') !== 'stream-json') return { prompt: input, shown: [], notShown: [] }

  const said: Said = { prompt: '', shown: [], notShown: [] }
  const words: string[] = []
  for (const line of input.split('\n').filter((candidate) => candidate.trim())) {
    let message: { type?: string; message?: { role?: string; content?: string | ContentBlock[] } }
    try {
      message = JSON.parse(line)
    } catch {
      process.stderr.write('Error parsing streaming input line: not valid JSON\n')
      process.exit(1)
    }
    if (message.type !== 'user' || message.message?.role !== 'user') continue
    const content = message.message.content
    for (const block of typeof content === 'string' ? [{ type: 'text', text: content }] : (content ?? [])) {
      if (block.type === 'text') {
        words.push(block.text ?? '')
      } else if (block.type === 'image') {
        const claimed = block.source?.media_type ?? 'no media type'
        const bytes = block.source?.type === 'base64' ? Buffer.from(block.source.data ?? '', 'base64') : Buffer.alloc(0)
        if (imageTypeOf(bytes) === claimed) said.shown.push(claimed)
        else said.notShown.push({ name: `picture ${said.shown.length + said.notShown.length + 1}`, reason: `what arrived is not ${claimed}` })
      }
    }
  }
  said.prompt = words.join('\n')
  return said
}

async function converse(options: Map<string, string>): Promise<number> {
  const { prompt, shown, notShown } = await readSaid(options)
  // a conversation to continue keeps its id; the fake "has" every conversation but the ones named missing-…
  const resumed = options.get('--resume')
  const session = resumed ?? randomUUID()
  const about = { session_id: session, parent_tool_use_id: null }
  const asked = options.get('--model')
  const model = `fake-claude-${asked ?? 'sonnet'}`
  let turns = 0

  const result = (fields: Record<string, unknown>) =>
    print({ type: 'result', subtype: 'success', is_error: false, num_turns: turns, api_error_status: null, modelUsage: { [model]: {} }, ...fields, ...about })

  // a tool server is given as --mcp-config: the JSON itself, as Triage Bridge passes it
  let server: { name: string; client?: McpClient } | undefined
  let tools: string[] = []
  const config = options.get('--mcp-config')
  if (config) {
    if (MODE === 'mcp-blocked') {
      process.stderr.write('Error: You cannot dynamically configure MCP servers when an enterprise MCP config is present\n')
      return 1
    }
    const [name, definition] = Object.entries((JSON.parse(config) as { mcpServers: Record<string, StdioServer> }).mcpServers)[0]
    server = { name }
    if (MODE !== 'mcp-failed') {
      try {
        server.client = await McpClient.connect(definition)
        tools = await server.client.tools()
      } catch {
        server.client = undefined
      }
    }
  }
  const prefix = server ? `mcp__${server.name}__` : ''
  // the tool Claude Code asks for permissions is its own business; the model never sees it
  const permissionTool = options.get('--permission-prompt-tool')
  const visible = tools.filter((name) => prefix + name !== permissionTool)

  print({
    type: 'system',
    subtype: 'init',
    model,
    tools: visible.map((name) => prefix + name),
    mcp_servers: server ? [{ name: server.name, status: server.client ? 'connected' : 'failed' }] : [],
    claude_code_version: VERSION,
    permissionMode: 'default',
    apiKeySource: 'none',
    ...about,
  })

  if (resumed?.startsWith('missing-')) {
    process.stderr.write(`No conversation found with session ID: ${resumed}\n`)
    result({ subtype: 'error_during_execution', is_error: true, result: undefined, errors: [`No conversation found with session ID: ${resumed}`] })
    return 1
  }
  if (MODE === 'signed-out') {
    result({ is_error: true, result: 'Not logged in · Please run /login' })
    return 1
  }
  if (asked && !KNOWN_MODELS.includes(asked)) {
    result({
      is_error: true,
      api_error_status: 404,
      result: `There's an issue with the selected model (${asked}). It may not exist or you may not have access to it. Run --model to pick a different model.`,
    })
    return 1
  }

  const maxTurns = Number(options.get('--max-turns') ?? Number.POSITIVE_INFINITY)
  class OutOfTurns extends Error {}
  const startTurn = (): string => {
    if (turns >= maxTurns) throw new OutOfTurns()
    turns += 1
    const id = `msg_fake_${turns}`
    print({ type: 'stream_event', event: { type: 'message_start', message: { id, model, role: 'assistant', content: [] } }, ...about })
    return id
  }
  const event = (fields: Record<string, unknown>) => print({ type: 'stream_event', event: fields, ...about })

  try {
    const call = async (name: string, input: Record<string, unknown>): Promise<string> => {
      const message = startTurn()
      const toolUse = { type: 'tool_use', id: `toolu_fake_${turns}`, name: prefix + name, input }
      event({ type: 'content_block_start', index: 0, content_block: { ...toolUse, input: {} } })
      event({ type: 'content_block_stop', index: 0 })
      event({ type: 'message_stop' })
      print({ type: 'assistant', message: { id: message, model, role: 'assistant', content: [toolUse] }, ...about })
      const output = await server!.client!.call(name, input, toolUse.id)
      print({ type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: toolUse.id, content: output }] }, ...about })
      return output
    }

    let { answer } = await scriptedRun('the fake Claude Code', prompt, visible, call)
    // the one-word reply to the app's "you stopped early" is left as the one word
    if (resumed && answer !== 'DONE') answer += ' This continues an earlier conversation.'
    // a test hook: what the bridge answers when Claude Code asks whether something may run
    if (permissionTool && server?.client && /\bask for a permission\b/i.test(prompt)) {
      const verdict = await server.client.call(permissionTool.slice(prefix.length), { tool_name: 'Bash', input: { command: 'ls' }, tool_use_id: 'toolu_fake_permission' }, 'toolu_fake_permission')
      answer += ` The permission answer was: ${verdict}`
    }
    // first of all, what it was shown: the pictures inside the message, and the ones the bridge said it could not hand over
    answer = withPictureReport(answer, pictureReport(shown, [...notShown, ...notShownIn(prompt)]))

    const message = startTurn()
    event({ type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } })
    for (const piece of pieces(answer)) {
      event({ type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: piece } })
      await sleep(15)
    }
    event({ type: 'content_block_stop', index: 0 })
    event({ type: 'message_stop' })
    print({ type: 'assistant', message: { id: message, model, role: 'assistant', content: [{ type: 'text', text: answer }] }, ...about })
    result({ result: answer })
    return 0
  } catch (error) {
    if (!(error instanceof OutOfTurns)) throw error
    result({ subtype: 'error_max_turns', is_error: true, result: undefined })
    return 1
  } finally {
    server?.client?.close()
  }
}

// ── the command line ─────────────────────────────────────────────────────────────

async function main(argv: string[]): Promise<number> {
  if (argv[0] === '--version') {
    process.stdout.write(`${VERSION} (Claude Code)\n`)
    return 0
  }
  if (argv[0] === '--help') {
    const current = MODE === 'old' ? '' : '  --tools <tools...>   Specify the list of available tools from the built-in set\n'
    const messages = TAKES_MESSAGES ? '  --input-format <format>  Input format (only works with --print): "text" (default), or "stream-json"\n' : ''
    const auth = MODE === 'old' ? '' : '  auth                 Manage authentication\n'
    process.stdout.write(`Usage: claude [options] [command] [prompt]\n\nOptions:\n  -p, --print          Print response and exit\n${messages}${current}\nCommands:\n${auth}`)
    return 0
  }
  if (argv[0] === 'auth') {
    const loggedIn = MODE !== 'signed-out'
    process.stdout.write(JSON.stringify({ loggedIn, authMethod: loggedIn ? 'fake' : 'none', apiProvider: 'firstParty' }) + '\n')
    return loggedIn ? 0 : 1
  }
  return converse(parseOptions(argv))
}

process.on('SIGTERM', () => process.exit(143))
main(process.argv.slice(2)).then(
  (code) => {
    process.exitCode = code
  },
  (error) => {
    process.stderr.write(`${error instanceof Error ? error.message : String(error)}\n`)
    process.exitCode = 1
  },
)
