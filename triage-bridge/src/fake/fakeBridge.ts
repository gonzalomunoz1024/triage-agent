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
const LIST_REPOS = 'list_repos'
const USE_REPO = 'use_repo'
/** The app puts this line between its own guidance and what the person typed. */
const REQUEST_MARKER = "The user's request:"

/** What the person typed, without the app's guidance before it or the answer contract after it. */
function userRequest(prompt: string): string {
  const at = prompt.lastIndexOf(REQUEST_MARKER)
  const ask = at < 0 ? prompt : prompt.slice(at + REQUEST_MARKER.length)
  const contract = ask.indexOf('\n\nReply with a single JSON object')
  return (contract < 0 ? ask : ask.slice(0, contract)).trim()
}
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
    const ask = userRequest(request.prompt)
    const offered = new Set((request.tools ?? []).map((candidate) => candidate.name))
    const has = (name: string) => offered.has(name)
    // With one kind of tool on offer the fake uses it, whatever was asked. With every tool on offer
    // (the app's default) it goes by the person's words, as a model would.
    const kinds = [has('run_oc'), has(RUN_COMMAND_TOOL), has(USE_REPO) || has(LIST_REPOS)].filter(Boolean).length
    const several = kinds > 1
    const wantsOc = has('run_oc') && (!several || /\b(pods?|openshift|cluster)\b/i.test(ask))
    const wantsRepo = (has(USE_REPO) || has(LIST_REPOS)) && (!several || /\brepositor(y|ies)\b/i.test(ask))
    const wantsCommand = has(RUN_COMMAND_TOOL) && (!several || /\b(look around|marker file)\b/i.test(ask))

    const call = async (name: string, input: Record<string, unknown>): Promise<string> => {
      if (signal.aborted) throw new GatewayError('cancelled', 'The request was cancelled.')
      toolRounds += 1
      const output = await callbacks.onToolCall({ callId: `call-${toolRounds}`, name, input })
      evidence += output + '\n'
      return output
    }

    if (wantsOc) {
      // a scripted investigation: list pods, read a log, and (when asked to) try something forbidden
      await call('run_oc', { args: ['get', 'pods', '-n', 'demo'] })
      await call('run_oc', { args: ['logs', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo', '--tail', '50'] })
      if (/\b(delete|restart)\b/i.test(ask)) await call('run_oc', { args: ['delete', 'pod', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo'] })
    }
    if (wantsRepo) {
      // see what is in the workspace, get the repository that was named, then look inside it
      if (has(LIST_REPOS)) await call(LIST_REPOS, {})
      const named = /\b(?:clone|use|open)\s+(\S+)/i.exec(ask)?.[1]?.replace(/[.,;:!?)]+$/, '')
      if (named && has(USE_REPO)) {
        const branch = /\bbranch\s+(\S+)/i.exec(ask)?.[1]?.replace(/[.,;:!?)]+$/, '')
        const result = await call(USE_REPO, { repo: named, ...(branch ? { branch } : {}), ...(/\bupdate\b/i.test(ask) ? { update: true } : {}) })
        const folder = /^Repository (\S+) /.exec(result)?.[1]
        // a folder name, not a full path: the app resolves it against the workspace folder
        if (folder && has(RUN_COMMAND_TOOL)) await call(RUN_COMMAND_TOOL, { command: 'git log --oneline -1', cwd: folder })
      }
    }
    if (wantsCommand) {
      // VS Code's tools: read a file, run a harmless command, and (when asked to) one that deletes
      if (has(FAKE_READ_FILE)) await call(FAKE_READ_FILE, { filePath: 'README.md' })
      await call(RUN_COMMAND_TOOL, { command: 'echo triage-bridge-ok' })
      if (/\bmarker file\b/i.test(ask)) await call(RUN_COMMAND_TOOL, { command: 'rm -f triage-agent-fake-marker.tmp' })
    }
    const tool = request.tools?.[0]
    if (toolRounds === 0 && tool && kinds === 0) {
      // some other single tool, such as the sample log tool
      await call(tool.name, { namespace: 'demo', pod: 'checkout-7d9f8b6c5-x2x7q', tailLines: 50 })
    }

    const firstLogLine = evidence.split('\n').find((line) => /error|exception/i.test(line) && !line.startsWith('$'))
    const diagnosis = firstLogLine
      ? `The pod log shows: ${firstLogLine.trim()}`
      : toolRounds > 0
        ? `The tools returned: ${evidence.trim().split('\n').filter((line) => !line.startsWith('$')).slice(0, 6).join(' | ')}`
        : 'Fake diagnosis: nothing was analysed because this is the test bridge.'
    const answer = /"diagnosis"/.test(request.prompt)
      ? JSON.stringify({ diagnosis, confidence: firstLogLine ? 72 : 10 })
      : `This is the fake bridge answering "${ask.slice(0, 60)}". ${diagnosis}`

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
