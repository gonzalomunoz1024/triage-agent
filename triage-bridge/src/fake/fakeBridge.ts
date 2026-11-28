/**
 * A stand-in for the VS Code extension, for testing the app without VS Code or Copilot.
 * Uses the real BridgeClient and protocol; only the language model is fake.
 *
 *   node dist/fake-bridge.js [ws://127.0.0.1:8790/ws/bridge]
 */
import * as os from 'node:os'
import { BridgeClient } from '../bridgeClient'
import { GatewayError, type LmGateway, type RunCallbacks, type RunRequest, type RunResult } from '../lm'
import type { BridgeTool, ModelInfo } from '../protocol'
import { invokeRunCommand, RUN_COMMAND_TOOL, runCommandTool, type ToolHost, type ToolRunResult } from '../toolHost'

const MODEL: ModelInfo = {
  id: 'fake-model',
  name: 'Fake model (test mode, not Copilot)',
  vendor: 'fake',
  family: 'fake',
  version: '0',
  maxInputTokens: 8000,
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

const FAKE_READ_FILE = 'copilot_readFile'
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
    ]
  }

  async invoke(name: string, input: unknown, signal: AbortSignal): Promise<ToolRunResult> {
    if (name === RUN_COMMAND_TOOL) return invokeRunCommand(input, COMMAND_FOLDER, signal)
    if (name === FAKE_READ_FILE) {
      const file = String((input as { filePath?: unknown } | null)?.filePath ?? 'unknown')
      return { content: `# sample text from the fake bridge for ${file}
service.name=checkout`, failed: false }
    }
    return { content: `The fake bridge has no tool named ${name}.`, failed: true }
  }
}

class FakeGateway implements LmGateway {
  async listModels(): Promise<ModelInfo[]> {
    return [MODEL]
  }

  async run(request: RunRequest, callbacks: RunCallbacks, signal: AbortSignal): Promise<RunResult> {
    if (request.modelId && request.modelId !== MODEL.id) {
      throw new GatewayError('model_not_found', `Model "${request.modelId}" is not available.`)
    }
    let toolRounds = 0
    let evidence = ''
    const tool = request.tools?.[0]
    const offered = new Set((request.tools ?? []).map((candidate) => candidate.name))
    if (offered.has(RUN_COMMAND_TOOL)) {
      // VS Code's tools: read a file, run a harmless command, and (when asked to) one that deletes
      const steps: Array<{ name: string; input: Record<string, unknown> }> = []
      if (offered.has(FAKE_READ_FILE)) steps.push({ name: FAKE_READ_FILE, input: { filePath: 'README.md' } })
      steps.push({ name: RUN_COMMAND_TOOL, input: { command: 'echo triage-bridge-ok' } })
      // a phrase the app's own instructions never use
      if (/\bmarker file\b/i.test(request.prompt)) {
        steps.push({ name: RUN_COMMAND_TOOL, input: { command: 'rm -f triage-agent-fake-marker.tmp' } })
      }
      for (const [index, step] of steps.entries()) {
        if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
        toolRounds += 1
        evidence += (await callbacks.onToolCall({ callId: `call-${index + 1}`, ...step })) + '\n'
      }
    } else if (tool?.name === 'run_oc') {
      // a scripted investigation: list pods, read a log, and (when asked to) try something forbidden
      const steps: string[][] = [
        ['get', 'pods', '-n', 'demo'],
        ['logs', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo', '--tail', '50'],
      ]
      // whole words only: the app's own instructions mention a container that "restarted"
      if (/\b(delete|restart)\b/i.test(request.prompt)) steps.push(['delete', 'pod', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo'])
      for (const [index, args] of steps.entries()) {
        if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
        toolRounds += 1
        evidence += (await callbacks.onToolCall({ callId: `call-${index + 1}`, name: tool.name, input: { args } })) + '\n'
      }
    } else if (tool) {
      toolRounds = 1
      evidence = await callbacks.onToolCall({
        callId: 'call-1',
        name: tool.name,
        input: { namespace: 'demo', pod: 'checkout-7d9f8b6c5-x2x7q', tailLines: 50 },
      })
    }

    const firstLogLine = evidence.split('\n').find((line) => /error|exception/i.test(line) && !line.startsWith('$'))
    const diagnosis = firstLogLine
      ? `The pod log shows: ${firstLogLine.trim()}`
      : offered.has(RUN_COMMAND_TOOL)
        ? `The tools returned: ${evidence.trim().split('\n').filter((line) => !line.startsWith('$')).slice(0, 6).join(' | ')}`
        : 'Fake diagnosis: nothing was analysed because this is the test bridge.'
    const answer = /"diagnosis"/.test(request.prompt)
      ? JSON.stringify({ diagnosis, confidence: firstLogLine ? 72 : 10 })
      : `This is the fake bridge answering "${request.prompt.slice(0, 60)}". ${diagnosis}`

    for (const word of answer.split(/(?<=\s)/)) {
      if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
      callbacks.onText(word)
      await sleep(15)
    }
    return { model: MODEL, toolRounds }
  }

  describeError(error: unknown): { code: string; message: string } {
    if (error instanceof GatewayError) return { code: error.code, message: error.message }
    return { code: 'bridge_error', message: error instanceof Error ? error.message : String(error) }
  }
}

const url = process.argv[2] ?? process.env.TRIAGE_BRIDGE_URL ?? 'ws://127.0.0.1:8790/ws/bridge'
const client = new BridgeClient({
  serverUrl: () => url,
  tokenFile: process.env.TRIAGE_BRIDGE_TOKEN_FILE,
  gateway: new FakeGateway(),
  toolHost: new FakeToolHost(),
  environment: () => ({
    fake: true,
    extensionVersion: 'fake',
    vscodeVersion: 'none',
    appName: 'fake-bridge',
    platform: `${process.platform} ${process.arch}`,
    lmApi: true,
    toolApi: true,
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
