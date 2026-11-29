/**
 * A stand-in for the VS Code extension, for testing the app without VS Code, Copilot or Claude.
 * Uses the real BridgeClient and protocol, and the real Claude gateway; only the models are fake:
 * Copilot's is in this file, Claude's is the fake Claude Code command next to it.
 *
 *   node dist/fake-bridge.js [ws://127.0.0.1:8790/ws/bridge]
 *
 * TRIAGE_FAKE_CLAUDE_PATH points the Claude agent at a real claude command instead.
 */
import * as os from 'node:os'
import * as path from 'node:path'
import { describeUnknownError, GatewayError, type AgentGateway, type RunCallbacks, type RunRequest, type RunResult } from '../agent'
import { BridgeClient } from '../bridgeClient'
import { inheritedEnv } from '../claude/claudeCli'
import { ClaudeCodeGateway, type ClaudeHost } from '../claude/claudeGateway'
import { loadImages } from '../images'
import type { AgentInfo, BridgeTool, ModelInfo } from '../protocol'
import { invokeRunCommand, RUN_COMMAND_TOOL, runCommandTool, type ToolHost, type ToolRunResult } from '../toolHost'
import { FAKE_CHAT_ONLY_EDIT, FAKE_READ_FILE, pictureReport, pieces, scriptedRun, withPictureReport } from './script'

const MODEL: ModelInfo = {
  id: 'fake-model',
  name: 'Fake model (test mode, not Copilot)',
  vendor: 'fake',
  family: 'fake',
  version: '0',
  maxInputTokens: 8000,
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

const COMMAND_FOLDER = process.env.TRIAGE_FAKE_FOLDER ?? os.tmpdir()

/**
 * Stands in for VS Code's tools. The command tool is the real one, so commands really run (in a
 * temporary folder); the file tool only pretends.
 */
class FakeToolHost implements ToolHost {
  async list(): Promise<BridgeTool[]> {
    return [
      runCommandTool(COMMAND_FOLDER),
      {
        name: FAKE_READ_FILE,
        source: 'vscode',
        tags: ['fake'],
        description: 'Reads a file from the workspace (fake: returns sample text).',
        inputSchema: { type: 'object', properties: { filePath: { type: 'string' } }, required: ['filePath'] },
      },
      {
        // Copilot's own editor is listed by a real VS Code too; the app must not offer it, because
        // outside VS Code's chat view it only ever fails
        name: FAKE_CHAT_ONLY_EDIT,
        source: 'vscode',
        tags: ['fake'],
        description: 'Replaces text in files (fake: fails the way the real one does outside the chat view).',
        inputSchema: { type: 'object', properties: { replacements: { type: 'array' } }, required: ['replacements'] },
      },
    ]
  }

  async invoke(name: string, input: unknown, signal: AbortSignal): Promise<ToolRunResult> {
    if (name === RUN_COMMAND_TOOL) return invokeRunCommand(input, COMMAND_FOLDER, signal)
    if (name === FAKE_READ_FILE) {
      const file = String((input as { filePath?: unknown } | null)?.filePath ?? 'unknown')
      return { content: `# sample text from the fake bridge for ${file}
service.name=checkout`, failed: false }
    }
    if (name === FAKE_CHAT_ONLY_EDIT) {
      // word for word what the real extension answers when the real tool refuses
      return {
        content: `VS Code could not run ${name}: Invalid input. Some of VS Code's tools only work inside its own chat view. Use triage_run_command or another tool instead.`,
        failed: true,
      }
    }
    return { content: `The fake bridge has no tool named ${name}.`, failed: true }
  }
}

class FakeCopilot implements AgentGateway {
  readonly id = 'copilot'
  readonly label = 'Copilot'

  async describe(): Promise<AgentInfo> {
    return { id: this.id, label: this.label, available: true, history: true, models: [MODEL], details: { fake: true } }
  }

  async run(request: RunRequest, callbacks: RunCallbacks, signal: AbortSignal): Promise<RunResult> {
    if (request.modelId && request.modelId !== MODEL.id) {
      throw new GatewayError('model_not_found', `Model "${request.modelId}" is not available.`)
    }
    const stopIfCancelled = () => {
      if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
    }
    // The pictures are read the way the real gateways read them: from the files the app names,
    // going by their own first bytes. So what this model says it was shown is what a real one
    // would have been handed, and a file that is missing or no picture is told apart here too.
    const pictures = await loadImages(request.images ?? [])
    const earlier = await loadImages((request.history ?? []).flatMap((message) => message.images ?? []))
    const report = pictureReport(
      pictures.flatMap((picture) => (picture.ok ? [picture.mimeType] : [])),
      pictures.flatMap((picture) => (picture.ok ? [] : [{ name: picture.name, reason: picture.reason }])),
      earlier.filter((picture) => picture.ok).length,
    )
    let calls = 0
    const names = (request.tools ?? []).map((tool) => tool.name)
    // call ids must not repeat within a session, as a real model's never do
    const run = Math.random().toString(36).slice(2, 8)
    const { answer, toolRounds } = await scriptedRun(
      'the fake bridge',
      request.prompt,
      names,
      (name, input) => {
        stopIfCancelled()
        return callbacks.onToolCall({ callId: `call-${run}-${++calls}`, name, input })
      },
      request.history,
    )
    for (const piece of pieces(withPictureReport(answer, report))) {
      stopIfCancelled()
      callbacks.onText(piece)
      await sleep(15)
    }
    return { model: MODEL, toolRounds }
  }

  describeError(error: unknown): { code: string; message: string } {
    return describeUnknownError(error)
  }
}

/** Claude Code as the fake bridge sees it: the fake command beside this file, or a real one. */
function claudeHost(): ClaudeHost {
  const real = process.env.TRIAGE_FAKE_CLAUDE_PATH
  return {
    locate: () =>
      real
        ? { command: real, args: [], source: 'setting' }
        : { command: process.execPath, args: [path.join(__dirname, 'fake-claude.js')], source: 'test' },
    env: () => inheritedEnv(process.env),
    cwd: () => COMMAND_FOLDER,
    relayRuntime: () => ({ command: process.execPath, env: {} }),
    extraModels: () => [],
    details: () => ({ fake: !real }),
    log: (line) => console.log(line),
  }
}

const url = process.argv[2] ?? process.env.TRIAGE_BRIDGE_URL ?? 'ws://127.0.0.1:8790/ws/bridge'
const client = new BridgeClient({
  serverUrl: () => url,
  tokenFile: process.env.TRIAGE_BRIDGE_TOKEN_FILE,
  agents: [new FakeCopilot(), new ClaudeCodeGateway(claudeHost())],
  toolHost: new FakeToolHost(),
  environment: () => ({
    fake: true,
    extensionVersion: 'fake',
    vscodeVersion: 'none',
    appName: 'fake-bridge',
    platform: `${process.platform} ${process.arch}`,
    lmApi: true,
    toolApi: true,
    imageApi: true,
    vscodeTools: [FAKE_READ_FILE],
    toolsAllowed: true,
    invokeToolApi: true,
    commandFolder: COMMAND_FOLDER,
  }),
  log: (line) => console.log(line),
  onState: () => undefined,
})
client.start()
process.on('SIGINT', () => {
  client.stop()
  process.exit(0)
})
