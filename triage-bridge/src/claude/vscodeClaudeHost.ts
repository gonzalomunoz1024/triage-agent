import * as vscode from 'vscode'
import { defaultFolder } from '../vscodeToolHost'
import { inheritedEnv, type ClaudeLocation } from './claudeCli'
import type { ClaudeHost } from './claudeGateway'
import { expandHome, findBundledClaude, findInstalledClaude } from './locate'

const CLAUDE_EXTENSION = 'anthropic.claude-code'

/**
 * Finds and sets up Claude Code the way the Claude Code extension in this VS Code does, so a run
 * started for the app behaves like one started from the Claude panel: the same program, and the
 * extension's own settings for its environment and its launcher.
 */
export function vsCodeClaudeHost(log: (line: string) => void): ClaudeHost {
  const mine = () => vscode.workspace.getConfiguration('triageBridge')
  const theirs = () => vscode.workspace.getConfiguration('claudeCode')
  const extension = () => vscode.extensions.getExtension(CLAUDE_EXTENSION)

  return {
    locate(): ClaudeLocation | undefined {
      const configured = mine().get<string>('claudePath', '').trim()
      if (configured) return { command: expandHome(configured), args: [], source: 'setting' }

      const bundled = extension() ? findBundledClaude(extension()!.extensionPath) : undefined
      const found = bundled ?? findInstalledClaude()
      if (!found) return undefined
      // the extension's own setting for firms that start Claude Code through a launcher of theirs
      const wrapper = theirs().get<string>('claudeProcessWrapper', '')?.trim()
      const source = bundled ? 'vscode-extension' : 'path'
      return wrapper ? { command: expandHome(wrapper), args: [found], source } : { command: found, args: [], source }
    },

    env(): NodeJS.ProcessEnv {
      return { ...inheritedEnv(process.env), ...claudeCodeEnvironment(theirs().get<unknown>('environmentVariables')) }
    },

    cwd: defaultFolder,

    relayRuntime: () => ({ command: process.execPath, env: { ELECTRON_RUN_AS_NODE: '1' } }),

    extraModels: () => (mine().get<string[]>('claudeModels', []) ?? []).map((id) => String(id).trim()).filter(Boolean),

    details() {
      const found = extension()
      return { claudeExtension: found ? { version: String(found.packageJSON.version), active: found.isActive } : null, folder: defaultFolder() }
    },

    log,
  }
}

/** The extension's `claudeCode.environmentVariables`: a list of {name, value}, or a plain object. */
export function claudeCodeEnvironment(setting: unknown): Record<string, string> {
  const env: Record<string, string> = {}
  if (Array.isArray(setting)) {
    for (const item of setting) {
      const { name, value } = (item ?? {}) as { name?: unknown; value?: unknown }
      if (typeof name === 'string' && name) env[name] = String(value ?? '')
    }
  } else if (setting && typeof setting === 'object') {
    for (const [name, value] of Object.entries(setting)) env[name] = String(value ?? '')
  }
  return env
}
