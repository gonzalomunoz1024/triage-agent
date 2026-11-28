import * as os from 'node:os'
import * as vscode from 'vscode'
import type { BridgeTool } from './protocol'
import { invokeRunCommand, RUN_COMMAND_TOOL, runCommandTool, type ToolHost, type ToolRunResult } from './toolHost'

const MAX_TOOLS = 300
const MAX_DESCRIPTION_CHARS = 1500
const MAX_RESULT_CHARS = 60_000

type LmWithTools = {
  tools?: readonly vscode.LanguageModelToolInformation[]
  invokeTool?: typeof vscode.lm.invokeTool
}

/**
 * VS Code's own tools (Copilot's terminal, file and search tools, and tools from other extensions
 * and MCP servers), plus the bridge's command tool.
 *
 * VS Code's tools are written for its chat view. Called from here they run without a chat session,
 * so some refuse or ask for confirmation in a VS Code dialog; whatever they answer is passed back.
 */
export class VsCodeToolHost implements ToolHost {
  constructor(private readonly allowed: () => boolean) {}

  async list(): Promise<BridgeTool[]> {
    if (!this.allowed()) return []
    const tools: BridgeTool[] = [runCommandTool(defaultFolder())]
    for (const tool of registeredTools().slice(0, MAX_TOOLS)) {
      if (tool.name === RUN_COMMAND_TOOL) continue
      tools.push({
        name: tool.name,
        description: (tool.description ?? '').slice(0, MAX_DESCRIPTION_CHARS),
        inputSchema: (tool.inputSchema as Record<string, unknown> | undefined) ?? { type: 'object', properties: {} },
        source: 'vscode',
        tags: [...(tool.tags ?? [])],
      })
    }
    return tools
  }

  async invoke(name: string, input: unknown, signal: AbortSignal): Promise<ToolRunResult> {
    if (!this.allowed()) {
      return { content: 'Tool use is switched off in VS Code (setting triageBridge.allowTools).', failed: true }
    }
    if (name === RUN_COMMAND_TOOL) return invokeRunCommand(input, defaultFolder(), signal)

    const lm = vscode.lm as LmWithTools | undefined
    if (typeof lm?.invokeTool !== 'function') {
      return { content: 'This VS Code cannot run tools for extensions (needs 1.95 or later).', failed: true }
    }
    if (!registeredTools().some((tool) => tool.name === name)) {
      return { content: `VS Code has no tool named ${name}. It may belong to an extension that is not active.`, failed: true }
    }
    const cancellation = new vscode.CancellationTokenSource()
    const onAbort = () => cancellation.cancel()
    signal.addEventListener('abort', onAbort)
    try {
      const result = await lm.invokeTool(
        name,
        // no chat request is behind this call, so there is no invocation token to pass
        { input: (input ?? {}) as object, toolInvocationToken: undefined },
        cancellation.token,
      )
      const text = flattenResult(result).trim()
      return { content: (text || '(the tool returned nothing)').slice(0, MAX_RESULT_CHARS), failed: false }
    } catch (error) {
      const reason = error instanceof Error ? error.message : String(error)
      return {
        content:
          `VS Code could not run ${name}: ${reason || 'no reason given'}. ` +
          `Some of VS Code's tools only work inside its own chat view. Use ${RUN_COMMAND_TOOL} or another tool instead.`,
        failed: true,
      }
    } finally {
      signal.removeEventListener('abort', onAbort)
      cancellation.dispose()
    }
  }
}

export function registeredTools(): readonly vscode.LanguageModelToolInformation[] {
  const tools = (vscode.lm as LmWithTools | undefined)?.tools
  return Array.isArray(tools) ? tools : []
}

/** The folder open in this window, or the home folder when none is. */
export function defaultFolder(): string {
  const folder = vscode.workspace.workspaceFolders?.find((candidate) => candidate.uri.scheme === 'file')
  return folder?.uri.fsPath ?? os.homedir()
}

/**
 * A tool result is a list of parts. Text parts carry their text; Copilot's own tools often answer
 * with a rendered prompt tree instead, whose text sits in nested `text` fields.
 */
export function flattenResult(result: { content?: unknown[] } | undefined): string {
  const pieces: string[] = []
  for (const part of result?.content ?? []) {
    if (part instanceof vscode.LanguageModelTextPart) {
      pieces.push(part.value)
    } else if (part && typeof part === 'object' && 'value' in part) {
      const value = (part as { value: unknown }).value
      if (typeof value === 'string') pieces.push(value)
      else collectText(value, pieces, 0)
    }
  }
  return pieces.join('\n')
}

function collectText(node: unknown, out: string[], depth: number): void {
  if (depth > 40 || node === null || node === undefined) return
  if (Array.isArray(node)) {
    for (const child of node) collectText(child, out, depth + 1)
    return
  }
  if (typeof node !== 'object') return
  const record = node as Record<string, unknown>
  if (typeof record.text === 'string' && record.text) out.push(record.text)
  for (const key of ['node', 'children', 'value']) {
    if (key in record && typeof record[key] === 'object') collectText(record[key], out, depth + 1)
  }
}
