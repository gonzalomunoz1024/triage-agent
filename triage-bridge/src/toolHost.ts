import {
  clampTimeoutMs,
  commandFailed,
  describeResult,
  DEFAULT_COMMAND_TIMEOUT_S,
  MAX_COMMAND_OUTPUT_CHARS,
  MAX_COMMAND_TIMEOUT_S,
  runCommand,
} from './commandRunner'
import type { BridgeTool } from './protocol'

export interface ToolRunResult {
  content: string
  failed: boolean
}

/**
 * The tools this bridge can run when the app asks. The app decides whether a call may run (its
 * approval rules, auto-run); the host only runs it.
 */
export interface ToolHost {
  list(): Promise<BridgeTool[]>
  invoke(name: string, input: unknown, signal: AbortSignal): Promise<ToolRunResult>
}

export const RUN_COMMAND_TOOL = 'triage_run_command'

/** The one tool Triage Bridge runs itself: a shell command on this machine. */
export function runCommandTool(baseDir: string): BridgeTool {
  return {
    name: RUN_COMMAND_TOOL,
    source: 'bridge',
    tags: ['terminal'],
    description:
      `Runs one shell command on the user's machine and returns what it printed and its exit code. ` +
      `Use it for command-line tools such as git, oc, kubectl, mvn, npm, grep, ls and cat. ` +
      `It runs in ${baseDir} unless cwd is given. Every call starts a new shell: a cd or an exported ` +
      `variable does not carry over to the next call, so chain steps with && in one command. ` +
      `The command cannot ask for input and must end by itself: no watch, tail -f or editors.`,
    inputSchema: {
      type: 'object',
      properties: {
        command: { type: 'string', description: 'The command line, exactly as it would be typed in a terminal.' },
        cwd: { type: 'string', description: 'Folder to run in: absolute, or relative to the default folder.' },
        timeoutSeconds: {
          type: 'number',
          description: `Stop the command after this many seconds. Default ${DEFAULT_COMMAND_TIMEOUT_S}, at most ${MAX_COMMAND_TIMEOUT_S}.`,
        },
      },
      required: ['command'],
    },
  }
}

/** Runs the bridge's own command tool. Shared by the VS Code tool host and the fake bridge. */
export async function invokeRunCommand(input: unknown, baseDir: string, signal: AbortSignal): Promise<ToolRunResult> {
  const fields = (input ?? {}) as { command?: unknown; cwd?: unknown; timeoutSeconds?: unknown }
  const command = typeof fields.command === 'string' ? fields.command.trim() : ''
  if (!command) return { content: 'No command was given. Pass {"command": "..."}.', failed: true }
  const timeoutMs = clampTimeoutMs(fields.timeoutSeconds)
  try {
    const result = await runCommand(
      {
        command,
        cwd: typeof fields.cwd === 'string' ? fields.cwd : undefined,
        baseDir,
        timeoutMs,
        maxOutputChars: MAX_COMMAND_OUTPUT_CHARS,
      },
      signal,
    )
    return { content: describeResult(command, result, timeoutMs), failed: commandFailed(result) }
  } catch (error) {
    return { content: `$ ${command}\n${error instanceof Error ? error.message : String(error)}`, failed: true }
  }
}
