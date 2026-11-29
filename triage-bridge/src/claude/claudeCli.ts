import { spawn } from 'node:child_process'

/** How to start Claude Code: an executable, and arguments that come before the bridge's own. */
export interface ClaudeLocation {
  command: string
  args: string[]
  /** Where it was found, for the app's details panel. */
  source: 'setting' | 'vscode-extension' | 'path' | 'test'
}

/** What a Claude Code install says about itself without being asked anything that costs. */
export interface ClaudeProbe {
  version: string
  /** Its own tools can be switched off, so that the app's tools are the only ones (`--tools`). */
  hasToolsOption: boolean
  /** It has the `auth` command, so asking for the login state is not taken for a prompt. */
  hasAuthCommand: boolean
  /** A prompt can be handed to it as a message with pictures in it (`--input-format stream-json`). */
  hasInputFormat: boolean
}

export interface ClaudeAuth {
  loggedIn?: boolean
  authMethod?: string
  apiProvider?: string
}

/** One line of Claude Code's `--output-format stream-json` output. Only the fields the bridge reads. */
export interface ClaudeMessage {
  type: string
  subtype?: string
  parent_tool_use_id?: string | null
  session_id?: string
  // system/init
  model?: string
  claude_code_version?: string
  mcp_servers?: Array<{ name?: string; status?: string }>
  // stream_event
  event?: {
    type?: string
    message?: { id?: string }
    content_block?: { type?: string; id?: string }
    delta?: { type?: string; text?: string }
  }
  // assistant
  message?: { id?: string; model?: string; content?: Array<{ type?: string; text?: string; id?: string }> }
  // result
  is_error?: boolean
  result?: string
  errors?: string[]
  num_turns?: number
  api_error_status?: number | null
  modelUsage?: Record<string, unknown>
}

export interface ClaudeExit {
  code: number | null
  /** The end of what it wrote to stderr: where it says why it stopped. */
  stderr: string
}

/**
 * Left out of what Claude Code inherits: markers that say "you are running inside another Claude
 * Code", which are present when the host itself was started from one, and the switch that turns
 * VS Code's executable into node.
 */
const NOT_INHERITED = ['CLAUDECODE', 'CLAUDE_CODE_ENTRYPOINT', 'CLAUDE_CODE_SSE_PORT', 'ELECTRON_RUN_AS_NODE']

/** The environment a Claude Code started by the bridge gets: the host's, without the markers above. */
export function inheritedEnv(base: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = { ...base }
  for (const name of NOT_INHERITED) delete env[name]
  return env
}

const QUICK_TIMEOUT_MS = 15_000
const STDERR_KEPT_CHARS = 4_000
const KILL_GRACE_MS = 2_000

/** Runs Claude Code for something that prints and ends at once (`--version`, `--help`). */
function capture(location: ClaudeLocation, args: string[], env: NodeJS.ProcessEnv): Promise<{ code: number | null; stdout: string; stderr: string }> {
  return new Promise((resolve, reject) => {
    const child = spawn(location.command, [...location.args, ...args], { env, stdio: ['ignore', 'pipe', 'pipe'] })
    let stdout = ''
    let stderr = ''
    const timer = setTimeout(() => {
      child.kill('SIGKILL')
      reject(new Error(`no answer after ${QUICK_TIMEOUT_MS / 1000} seconds`))
    }, QUICK_TIMEOUT_MS)
    child.stdout.on('data', (data: Buffer) => (stdout += data.toString('utf8')))
    child.stderr.on('data', (data: Buffer) => (stderr += data.toString('utf8')))
    child.on('error', (error) => {
      clearTimeout(timer)
      reject(error)
    })
    child.on('close', (code) => {
      clearTimeout(timer)
      resolve({ code, stdout, stderr })
    })
  })
}

export async function probe(location: ClaudeLocation, env: NodeJS.ProcessEnv): Promise<ClaudeProbe> {
  const version = await capture(location, ['--version'], env)
  const number = /\d+\.\d+\.\d+\S*/.exec(version.stdout)?.[0]
  if (version.code !== 0 || !number) {
    throw new Error((version.stderr || version.stdout).trim().split('\n')[0] || `exit code ${version.code}`)
  }
  const help = (await capture(location, ['--help'], env)).stdout
  return {
    version: number,
    hasToolsOption: /^\s+--tools\b/m.test(help),
    hasAuthCommand: /^\s+auth\b/m.test(help),
    hasInputFormat: /^\s+--input-format\b/m.test(help),
  }
}

/** The login state, or undefined when this Claude Code cannot say. Never asks the model anything. */
export async function authStatus(location: ClaudeLocation, env: NodeJS.ProcessEnv): Promise<ClaudeAuth | undefined> {
  try {
    const { stdout } = await capture(location, ['auth', 'status', '--json'], env)
    const parsed = JSON.parse(stdout) as Record<string, unknown>
    return {
      loggedIn: typeof parsed.loggedIn === 'boolean' ? parsed.loggedIn : undefined,
      authMethod: typeof parsed.authMethod === 'string' ? parsed.authMethod : undefined,
      apiProvider: typeof parsed.apiProvider === 'string' ? parsed.apiProvider : undefined,
    }
  } catch {
    return undefined
  }
}

export interface ClaudeRun {
  location: ClaudeLocation
  args: string[]
  /**
   * Written to its standard input, which is how a long prompt is passed: the prompt as text, or,
   * with `--input-format stream-json` among the arguments, one line of JSON that holds it.
   */
  prompt: string
  cwd: string
  env: NodeJS.ProcessEnv
  signal: AbortSignal
  onMessage(message: ClaudeMessage): void
}

/**
 * Runs Claude Code once in its scripted mode and hands over each line it prints as it arrives.
 * Resolves when the process has ended, however it ended; rejects only when it could not start.
 */
export function runClaude(run: ClaudeRun): Promise<ClaudeExit> {
  return new Promise((resolve, reject) => {
    if (run.signal.aborted) {
      reject(new Error('Cancelled before Claude Code started.'))
      return
    }
    // detached, so that stopping it also stops what it started (the relay to the app's tools)
    const child = spawn(run.location.command, [...run.location.args, ...run.args], {
      cwd: run.cwd,
      env: run.env,
      detached: process.platform !== 'win32',
      stdio: ['pipe', 'pipe', 'pipe'],
    })
    let buffer = ''
    let stderr = ''
    let settled = false
    let killTimer: NodeJS.Timeout | undefined

    const kill = (signal: NodeJS.Signals) => {
      try {
        if (child.pid && process.platform !== 'win32') process.kill(-child.pid, signal)
        else child.kill(signal)
      } catch {
        child.kill(signal)
      }
    }
    const onAbort = () => {
      kill('SIGTERM')
      killTimer = setTimeout(() => kill('SIGKILL'), KILL_GRACE_MS)
    }
    run.signal.addEventListener('abort', onAbort)
    const finish = (settle: () => void) => {
      if (settled) return
      settled = true
      if (killTimer) clearTimeout(killTimer)
      run.signal.removeEventListener('abort', onAbort)
      settle()
    }

    const line = (text: string) => {
      const trimmed = text.trim()
      if (!trimmed.startsWith('{')) return
      let message: ClaudeMessage
      try {
        message = JSON.parse(trimmed) as ClaudeMessage
      } catch {
        return
      }
      if (typeof message.type === 'string') run.onMessage(message)
    }
    child.stdout.setEncoding('utf8')
    child.stdout.on('data', (chunk: string) => {
      buffer += chunk
      for (let end = buffer.indexOf('\n'); end >= 0; end = buffer.indexOf('\n')) {
        line(buffer.slice(0, end))
        buffer = buffer.slice(end + 1)
      }
    })
    child.stderr.setEncoding('utf8')
    child.stderr.on('data', (chunk: string) => {
      stderr = (stderr + chunk).slice(-STDERR_KEPT_CHARS)
    })
    child.on('error', (error) => finish(() => reject(error)))
    child.on('close', (code) => {
      if (buffer) line(buffer)
      finish(() => resolve({ code, stderr }))
    })
    // a prompt it does not read (it failed at once) must not take the bridge down
    child.stdin.on('error', () => undefined)
    child.stdin.end(run.prompt)
  })
}
