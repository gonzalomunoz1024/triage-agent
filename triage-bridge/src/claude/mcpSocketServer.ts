import * as fs from 'node:fs'
import * as net from 'node:net'
import * as os from 'node:os'
import * as path from 'node:path'

export interface McpTool {
  name: string
  description: string
  /** JSON Schema for the tool's input object. */
  inputSchema?: Record<string, unknown>
}

export interface McpCallResult {
  text: string
  isError?: boolean
}

export interface McpHandlers {
  tools: McpTool[]
  /** @param toolUseId the model's own id for this call, when the client passes it along */
  call(name: string, input: Record<string, unknown>, toolUseId: string | undefined): Promise<McpCallResult>
}

interface JsonRpcMessage {
  jsonrpc?: string
  id?: string | number | null
  method?: string
  params?: Record<string, unknown>
}

const FALLBACK_PROTOCOL = '2024-11-05'
const EMPTY_SCHEMA = { type: 'object', properties: {} }
/** A line longer than this is not a tool call; the connection is dropped rather than buffered forever. */
const MAX_LINE_CHARS = 16 * 1024 * 1024

/**
 * What the client is told to start as its MCP server: a few lines that copy its input to the
 * socket below and the socket's answers to its output. The first argument is the socket's path.
 */
const RELAY_SCRIPT =
  "const s=require('net').connect(process.argv[1]);process.stdin.pipe(s);s.pipe(process.stdout);" +
  "s.on('close',()=>process.exit(0));s.on('error',()=>process.exit(1));process.stdin.on('end',()=>s.end())"

/**
 * Serves one run's tools over the Model Context Protocol, which is how Claude Code takes tools
 * from outside. Only the part a tool server needs is spoken: initialize, tools/list, tools/call.
 *
 * Nothing listens on a network port. The server is a Unix socket in a folder only this user can
 * enter, and it lives exactly as long as the run. Claude Code reaches it through a relay it starts
 * itself as an ordinary stdio MCP server, see {@link stdioConfig}.
 */
export class McpSocketServer {
  private readonly sockets = new Set<net.Socket>()

  private constructor(
    readonly name: string,
    readonly socketPath: string,
    private readonly folder: string,
    private readonly server: net.Server,
  ) {}

  static async start(name: string, handlers: McpHandlers): Promise<McpSocketServer> {
    // mkdtemp makes the folder with mode 0700; the name is kept short because a socket path is
    // limited to about a hundred characters
    const folder = fs.mkdtempSync(path.join(os.tmpdir(), 'tb-'))
    const socketPath = path.join(folder, 's')
    const server = net.createServer()
    const started = new McpSocketServer(name, socketPath, folder, server)
    server.on('connection', (socket) => started.serve(socket, handlers))
    try {
      await new Promise<void>((resolve, reject) => {
        server.once('error', reject)
        server.listen(socketPath, resolve)
      })
    } catch (error) {
      fs.rmSync(folder, { recursive: true, force: true })
      throw error
    }
    return started
  }

  /**
   * The entry for Claude Code's `--mcp-config`.
   *
   * @param runtime something that runs JavaScript like node does: node itself, or VS Code's own
   *                executable with ELECTRON_RUN_AS_NODE set
   */
  stdioConfig(runtime: { command: string; env: Record<string, string> }): Record<string, unknown> {
    return {
      mcpServers: {
        [this.name]: { type: 'stdio', command: runtime.command, args: ['-e', RELAY_SCRIPT, this.socketPath], env: runtime.env },
      },
    }
  }

  async close(): Promise<void> {
    for (const socket of this.sockets) socket.destroy()
    await new Promise<void>((resolve) => this.server.close(() => resolve()))
    fs.rmSync(this.folder, { recursive: true, force: true })
  }

  private serve(socket: net.Socket, handlers: McpHandlers): void {
    this.sockets.add(socket)
    let buffer = ''
    const reply = (message: Record<string, unknown>) => {
      if (!socket.destroyed) socket.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n')
    }
    socket.setEncoding('utf8')
    socket.on('data', (chunk: string) => {
      buffer += chunk
      if (buffer.length > MAX_LINE_CHARS) {
        socket.destroy()
        return
      }
      for (let end = buffer.indexOf('\n'); end >= 0; end = buffer.indexOf('\n')) {
        const line = buffer.slice(0, end).trim()
        buffer = buffer.slice(end + 1)
        if (!line) continue
        let message: JsonRpcMessage
        try {
          message = JSON.parse(line) as JsonRpcMessage
        } catch {
          reply({ id: null, error: { code: -32700, message: 'Parse error' } })
          continue
        }
        void this.handle(message, handlers, reply)
      }
    })
    socket.on('error', () => undefined)
    socket.on('close', () => this.sockets.delete(socket))
  }

  private async handle(message: JsonRpcMessage, handlers: McpHandlers, reply: (message: Record<string, unknown>) => void): Promise<void> {
    const { id, method, params } = message
    // a notification, or an answer to something this server never asks
    if (typeof method !== 'string' || id === undefined || id === null) return
    switch (method) {
      case 'initialize':
        reply({
          id,
          result: {
            protocolVersion: typeof params?.protocolVersion === 'string' ? params.protocolVersion : FALLBACK_PROTOCOL,
            capabilities: { tools: {} },
            serverInfo: { name: this.name, version: '1' },
          },
        })
        return
      case 'ping':
        reply({ id, result: {} })
        return
      case 'tools/list':
        reply({
          id,
          result: {
            tools: handlers.tools.map((tool) => ({
              name: tool.name,
              description: tool.description,
              inputSchema: tool.inputSchema?.type === 'object' ? tool.inputSchema : EMPTY_SCHEMA,
            })),
          },
        })
        return
      case 'tools/call': {
        const name = typeof params?.name === 'string' ? params.name : ''
        const input = params?.arguments && typeof params.arguments === 'object' ? (params.arguments as Record<string, unknown>) : {}
        const meta = params?._meta as Record<string, unknown> | undefined
        const toolUseId = typeof meta?.['claudecode/toolUseId'] === 'string' ? (meta['claudecode/toolUseId'] as string) : undefined
        let result: McpCallResult
        try {
          result = await handlers.call(name, input, toolUseId)
        } catch (error) {
          result = { text: `Tool ${name} failed: ${error instanceof Error ? error.message : String(error)}`, isError: true }
        }
        reply({ id, result: { content: [{ type: 'text', text: result.text }], isError: result.isError === true } })
        return
      }
      default:
        reply({ id, error: { code: -32601, message: `Method not found: ${method}` } })
    }
  }
}
