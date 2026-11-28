import { spawn } from 'node:child_process'
import * as fs from 'node:fs'
import * as os from 'node:os'
import * as path from 'node:path'

export interface CommandRequest {
  command: string
  /** Folder to run in. Relative paths are resolved against `baseDir`. */
  cwd?: string
  baseDir: string
  timeoutMs: number
  maxOutputChars: number
}

export interface CommandResult {
  /** null when the process was killed before it could exit by itself */
  exitCode: number | null
  /** stdout and stderr in the order they arrived */
  output: string
  timedOut: boolean
  truncated: boolean
  cwd: string
}

export const DEFAULT_COMMAND_TIMEOUT_S = 60
export const MAX_COMMAND_TIMEOUT_S = 600
export const MAX_COMMAND_OUTPUT_CHARS = 30_000

/**
 * Runs one command line in the user's shell and waits for it to end. No terminal is attached, so
 * a command that asks a question sees end-of-file instead of hanging. Has no dependency on the
 * VS Code API, so the fake bridge and the tests run the same code.
 */
export function runCommand(request: CommandRequest, signal: AbortSignal): Promise<CommandResult> {
  const cwd = resolveCwd(request.cwd, request.baseDir)
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new Error('Cancelled before the command started.'))
      return
    }
    if (!fs.existsSync(cwd)) {
      reject(new Error(`The folder ${cwd} does not exist.`))
      return
    }
    // a login shell, so PATH matches what the person gets in Terminal; detached, so the whole
    // process group can be stopped
    const windows = process.platform === 'win32'
    const child = spawn(userShell(), windows ? ['/d', '/s', '/c', request.command] : ['-lc', request.command], {
      cwd,
      detached: process.platform !== 'win32',
      stdio: ['ignore', 'pipe', 'pipe'],
      env: { ...process.env, TERM: 'dumb', NO_COLOR: '1', PAGER: 'cat', GIT_PAGER: 'cat', GIT_TERMINAL_PROMPT: '0' },
    })

    let output = ''
    let truncated = false
    let timedOut = false
    let settled = false

    const kill = () => {
      try {
        if (child.pid && process.platform !== 'win32') process.kill(-child.pid, 'SIGKILL')
        else child.kill('SIGKILL')
      } catch {
        child.kill('SIGKILL')
      }
    }
    const collect = (data: Buffer) => {
      if (truncated) return
      output += data.toString('utf8')
      if (output.length > request.maxOutputChars) {
        output = output.slice(0, request.maxOutputChars)
        truncated = true
        kill()
      }
    }
    const timer = setTimeout(() => {
      timedOut = true
      kill()
    }, request.timeoutMs)
    const onAbort = () => kill()
    signal.addEventListener('abort', onAbort)

    const finish = (exitCode: number | null) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      signal.removeEventListener('abort', onAbort)
      if (signal.aborted) reject(new Error('The command was cancelled.'))
      else resolve({ exitCode, output, timedOut, truncated, cwd })
    }

    child.stdout?.on('data', collect)
    child.stderr?.on('data', collect)
    child.on('error', (error) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      signal.removeEventListener('abort', onAbort)
      reject(new Error(`Could not start the shell: ${error.message}`))
    })
    child.on('close', (code) => finish(code))
  })
}

/** The text handed back to the model: the command, what it printed, and how it ended. */
export function describeResult(command: string, result: CommandResult, timeoutMs: number): string {
  const lines = [`$ ${command}`, result.output.trimEnd() || '(no output)']
  if (result.timedOut) lines.push(`[stopped: still running after ${Math.round(timeoutMs / 1000)} seconds]`)
  else if (result.truncated) lines.push('[stopped: too much output. Narrow the command, for example with head, tail or grep.]')
  else if (result.exitCode !== 0) lines.push(`[exit code ${result.exitCode ?? 'unknown'}]`)
  return lines.join('\n')
}

export function commandFailed(result: CommandResult): boolean {
  return result.timedOut || (!result.truncated && result.exitCode !== 0)
}

export function clampTimeoutMs(seconds: unknown): number {
  const asked = typeof seconds === 'number' && Number.isFinite(seconds) ? seconds : DEFAULT_COMMAND_TIMEOUT_S
  return Math.min(MAX_COMMAND_TIMEOUT_S, Math.max(1, Math.floor(asked))) * 1000
}

function resolveCwd(cwd: string | undefined, baseDir: string): string {
  if (!cwd || !cwd.trim()) return baseDir
  const expanded = cwd.startsWith('~') ? path.join(os.homedir(), cwd.slice(1)) : cwd
  return path.isAbsolute(expanded) ? expanded : path.resolve(baseDir, expanded)
}

function userShell(): string {
  if (process.platform === 'win32') return process.env.ComSpec ?? 'cmd.exe'
  const shell = process.env.SHELL
  if (shell && fs.existsSync(shell)) return shell
  return fs.existsSync('/bin/zsh') ? '/bin/zsh' : '/bin/sh'
}
