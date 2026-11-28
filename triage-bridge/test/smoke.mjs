#!/usr/bin/env node
// Loads the bundled extension with a stand-in for the `vscode` module and drives it the way the
// app does. This checks the bundle, activation, the protocol and the tool loop. It cannot check
// Copilot itself: that is what "Triage Bridge: Ping Copilot" on a real machine is for.
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs'
import Module, { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const require = createRequire(import.meta.url)
const { WebSocketServer } = require('ws')

// the extension reads ~/.triage-agent/bridge-token, so give it a throwaway home
const home = mkdtempSync(join(tmpdir(), 'triage-bridge-smoke-'))
process.env.HOME = home
process.env.USERPROFILE = home
mkdirSync(join(home, '.triage-agent'))
writeFileSync(join(home, '.triage-agent', 'bridge-token'), 'smoke-test-token-0123456789abcdef\n')

let failures = 0
const check = (name, ok, detail = '') => {
  console.log(`${ok ? '  ok  ' : ' FAIL '} ${name}${ok ? '' : `  ${detail}`}`)
  if (!ok) failures += 1
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

// ── a stand-in for the parts of the VS Code API the extension uses ───────────
class LanguageModelTextPart {
  constructor(value) {
    this.value = value
  }
}
class LanguageModelToolCallPart {
  constructor(callId, name, input) {
    Object.assign(this, { callId, name, input })
  }
}
class LanguageModelToolResultPart {
  constructor(callId, content) {
    Object.assign(this, { callId, content })
  }
}
class LanguageModelError extends Error {
  static NoPermissions(message) {
    return new LanguageModelError(message, 'NoPermissions')
  }
  static Blocked(message) {
    return new LanguageModelError(message, 'Blocked')
  }
  static NotFound(message) {
    return new LanguageModelError(message, 'NotFound')
  }
  constructor(message, code) {
    super(message)
    this.code = code
  }
}
class CancellationError extends Error {}
class CancellationTokenSource {
  constructor() {
    const listeners = []
    this.token = {
      isCancellationRequested: false,
      onCancellationRequested: (fn) => listeners.push(fn),
    }
    this.cancel = () => {
      this.token.isCancellationRequested = true
      listeners.forEach((fn) => fn())
    }
  }
  dispose() {}
}

const shown = { info: [], warning: [], error: [] }
const commands = new Map()
const settings = { serverUrl: '', autoConnect: true, preferredModelFamily: '' }
let modelBehaviour = 'tool-then-answer'
const requests = []

const copilotModel = {
  id: 'copilot-gpt-test',
  name: 'GPT Test',
  vendor: 'copilot',
  family: 'gpt-test',
  version: '1',
  maxInputTokens: 64000,
  async sendRequest(messages, options, token) {
    requests.push({ messages, options })
    if (modelBehaviour === 'no-permission') throw LanguageModelError.NoPermissions('user did not consent')
    const lastMessage = messages.at(-1)
    const hasToolResult = Array.isArray(lastMessage.content) && lastMessage.content[0] instanceof LanguageModelToolResultPart
    async function* stream() {
      if (modelBehaviour === 'hang') {
        await new Promise((_, reject) => token.onCancellationRequested(() => reject(new CancellationError('cancelled'))))
      }
      if (modelBehaviour === 'always-tools' && !(hasToolResult && lastMessage.content[0].content[0].value.startsWith('Not run'))) {
        yield new LanguageModelToolCallPart(`loop-${requests.length}`, options.tools[0].name, { step: requests.length })
        return
      }
      if (modelBehaviour === 'ignores-the-limit') {
        yield new LanguageModelToolCallPart(`loop-${requests.length}`, options.tools[0].name, {})
        return
      }
      if (options.tools?.length && !hasToolResult) {
        yield new LanguageModelTextPart('Let me check the logs. ')
        yield new LanguageModelToolCallPart('call-42', options.tools[0].name, { namespace: 'demo', pod: 'checkout-1' })
        return
      }
      const evidence = hasToolResult ? lastMessage.content[0].content[0].value : 'no tools'
      yield new LanguageModelTextPart('The answer is ')
      yield new LanguageModelTextPart(`based on: ${evidence}`)
    }
    return { stream: stream() }
  },
}

const vscode = {
  version: '1.99.0-smoke',
  env: { appName: 'Smoke Test Code', remoteName: undefined, clipboard: { writeText: async () => {} } },
  StatusBarAlignment: { Left: 1, Right: 2 },
  ProgressLocation: { Notification: 15 },
  LanguageModelChatToolMode: { Auto: 1, Required: 2 },
  LanguageModelTextPart,
  LanguageModelToolCallPart,
  LanguageModelToolResultPart,
  LanguageModelError,
  CancellationError,
  CancellationTokenSource,
  LanguageModelChatMessage: {
    User: (content) => ({ role: 'user', content }),
    Assistant: (content) => ({ role: 'assistant', content }),
  },
  window: {
    createOutputChannel: () => ({ appendLine: () => {}, show: () => {}, dispose: () => {} }),
    createStatusBarItem: () => ({ show: () => {}, dispose: () => {}, text: '', tooltip: '', command: '' }),
    showInformationMessage: async (message) => void shown.info.push(message),
    showWarningMessage: async (message) => void shown.warning.push(message),
    showErrorMessage: async (message) => void shown.error.push(message),
    showQuickPick: async () => undefined,
    withProgress: async (_options, task) => task({}, { onCancellationRequested: () => {} }),
  },
  workspace: {
    getConfiguration: () => ({ get: (key, fallback) => settings[key] ?? fallback }),
    onDidChangeConfiguration: () => ({ dispose: () => {} }),
  },
  commands: {
    registerCommand: (id, fn) => (commands.set(id, fn), { dispose: () => commands.delete(id) }),
    executeCommand: async (id, ...args) => commands.get(id)?.(...args),
  },
  extensions: { getExtension: (id) => (id === 'GitHub.copilot-chat' ? { packageJSON: { version: '0.99.0' }, isActive: true } : undefined) },
  lm: {
    selectChatModels: async (selector) => (!selector || selector.vendor === 'copilot' ? [copilotModel] : []),
    tools: [{ name: 'run_in_terminal', description: 'Run a command', tags: [] }, { name: 'copilot_readFile', description: 'Read a file', tags: [] }],
    onDidChangeChatModels: () => ({ dispose: () => {} }),
  },
}

const originalLoad = Module._load
Module._load = function (request, ...rest) {
  return request === 'vscode' ? vscode : originalLoad.call(this, request, ...rest)
}

// ── a stand-in for the app: accepts the bridge connection and records its messages ──
const server = new WebSocketServer({ port: 0, host: '127.0.0.1' })
await new Promise((resolve) => server.once('listening', resolve))
settings.serverUrl = `ws://127.0.0.1:${server.address().port}/ws/bridge`
const received = []
let socket
let authorization
server.on('connection', (ws, request) => {
  socket = ws
  authorization = request.headers.authorization
  ws.on('message', (data) => received.push(JSON.parse(data.toString())))
})
const waitForMessage = async (predicate, what) => {
  for (let i = 0; i < 100; i++) {
    const found = received.find(predicate)
    if (found) return found
    await sleep(50)
  }
  throw new Error(`timed out waiting for ${what}; got ${JSON.stringify(received)}`)
}

const context = { subscriptions: [], extension: { packageJSON: { version: '0.0.2' } } }
try {
  const extension = require(join(here, '../dist/extension.js'))
  extension.activate(context)
  check('all commands are registered', ['pingCopilot', 'reconnect', 'showLog', 'copyDiagnostics', 'menu'].every((c) => commands.has(`triageBridge.${c}`)))

  const hello = await waitForMessage((m) => m.type === 'hello', 'hello')
  check('connects with the pairing token', authorization === 'Bearer smoke-test-token-0123456789abcdef', authorization)
  check('hello lists the Copilot models', hello.protocol === 1 && hello.models[0]?.id === 'copilot-gpt-test')
  check('hello describes the environment', hello.environment.vscodeVersion === '1.99.0-smoke' && hello.environment.lmApi === true && hello.environment.toolApi === true && hello.environment.copilotChatExtension?.version === '0.99.0', JSON.stringify(hello.environment))
  check('hello names the tools registered in VS Code', JSON.stringify(hello.environment.vscodeTools) === '["copilot_readFile","run_in_terminal"]', JSON.stringify(hello.environment.vscodeTools))

  console.log('prompt with a tool call')
  socket.send(JSON.stringify({ type: 'prompt', id: 'p1', prompt: 'Why is checkout failing?', tools: [{ name: 'get_pod_logs', description: 'logs', inputSchema: { type: 'object' } }] }))
  const call = await waitForMessage((m) => m.type === 'tool_call' && m.id === 'p1', 'tool_call')
  check('forwards the tool call to the app', call.name === 'get_pod_logs' && call.callId === 'call-42' && call.input.pod === 'checkout-1')
  check('offers the tools to the model in auto mode', requests[0].options.tools[0].name === 'get_pod_logs' && requests[0].options.toolMode === 1 && typeof requests[0].options.justification === 'string')
  socket.send(JSON.stringify({ type: 'tool_result', id: 'p1', callId: 'call-42', content: 'ERROR Connection refused' }))
  const done = await waitForMessage((m) => m.type === 'done' && m.id === 'p1', 'done')
  const answer = received.filter((m) => m.type === 'chunk' && m.id === 'p1').map((m) => m.text).join('')
  check('hands the tool result back to the model', answer === 'Let me check the logs. The answer is based on: ERROR Connection refused', answer)
  check('second request carries the assistant tool call and the tool result', requests[1].messages.length === 3 && requests[1].messages[1].role === 'assistant' && requests[1].messages[2].content[0].callId === 'call-42')
  check('done reports the model and one tool round', done.model.name === 'GPT Test' && done.toolRounds === 1)

  console.log('prompt without tools')
  socket.send(JSON.stringify({ type: 'prompt', id: 'p2', prompt: 'hello', modelId: 'copilot-gpt-test' }))
  const done2 = await waitForMessage((m) => m.type === 'done' && m.id === 'p2', 'done p2')
  check('plain prompt completes with no tool rounds', done2.toolRounds === 0)
  socket.send(JSON.stringify({ type: 'prompt', id: 'p3', prompt: 'hello', modelId: 'missing-model' }))
  const missing = await waitForMessage((m) => m.type === 'error' && m.id === 'p3', 'error p3')
  check('unknown model id is reported', missing.code === 'model_not_found')

  console.log('tool round budget')
  const oneTool = [{ name: 'run_oc', description: 'oc', inputSchema: { type: 'object' } }]
  const answerCalls = (id) => {
    const seen = new Set()
    return setInterval(() => {
      for (const m of received) {
        if (m.type === 'tool_call' && m.id === id && !seen.has(m.callId)) {
          seen.add(m.callId)
          socket.send(JSON.stringify({ type: 'tool_result', id, callId: m.callId, content: 'pods listed' }))
        }
      }
    }, 10)
  }
  modelBehaviour = 'always-tools'
  let answering = answerCalls('p6')
  socket.send(JSON.stringify({ type: 'prompt', id: 'p6', prompt: 'investigate', tools: oneTool, maxToolRounds: 3 }))
  const done6 = await waitForMessage((m) => (m.type === 'done' || m.type === 'error') && m.id === 'p6', 'done p6')
  clearInterval(answering)
  const calls6 = received.filter((m) => m.type === 'tool_call' && m.id === 'p6').length
  check('runs exactly the number of tool rounds the app allows', done6.type === 'done' && done6.toolRounds === 3 && calls6 === 3, JSON.stringify({ done6, calls6 }))
  const answer6 = received.filter((m) => m.type === 'chunk' && m.id === 'p6').map((m) => m.text).join('')
  check('lets the model conclude when the rounds run out', answer6.includes('based on: Not run: the limit of 3 tool rounds'), answer6)

  modelBehaviour = 'ignores-the-limit'
  answering = answerCalls('p7')
  socket.send(JSON.stringify({ type: 'prompt', id: 'p7', prompt: 'investigate', tools: oneTool, maxToolRounds: 2 }))
  const failed7 = await waitForMessage((m) => (m.type === 'done' || m.type === 'error') && m.id === 'p7', 'error p7')
  clearInterval(answering)
  check('fails a model that keeps asking after the limit', failed7.type === 'error' && failed7.code === 'too_many_tool_rounds' && received.filter((m) => m.type === 'tool_call' && m.id === 'p7').length === 2, JSON.stringify(failed7))

  console.log('consent not granted')
  modelBehaviour = 'no-permission'
  socket.send(JSON.stringify({ type: 'prompt', id: 'p4', prompt: 'hello' }))
  const denied = await waitForMessage((m) => m.type === 'error' && m.id === 'p4', 'error p4')
  check('reports no_permission with what to do', denied.code === 'no_permission' && denied.message.includes('Ping Copilot'))
  await sleep(50)
  check('offers the Ping Copilot action in VS Code', shown.warning.length === 1 && shown.warning[0].includes('Triage Bridge'))

  console.log('cancel')
  modelBehaviour = 'hang'
  socket.send(JSON.stringify({ type: 'prompt', id: 'p5', prompt: 'hello' }))
  await sleep(100)
  socket.send(JSON.stringify({ type: 'cancel', id: 'p5' }))
  const cancelled = await waitForMessage((m) => m.type === 'error' && m.id === 'p5', 'error p5')
  check('cancel stops the request', cancelled.code === 'cancelled')

  console.log('ping command')
  modelBehaviour = 'tool-then-answer'
  await commands.get('triageBridge.pingCopilot')()
  check('Ping Copilot reports the answer and the model count', shown.info.some((m) => m.includes('GPT Test') && m.includes('1 model(s)')), JSON.stringify(shown))
  modelBehaviour = 'no-permission'
  await commands.get('triageBridge.pingCopilot')()
  check('Ping Copilot shows a failure clearly', shown.error.some((m) => m.includes('has not been approved')), JSON.stringify(shown.error))

  console.log('reconnect')
  const helloCount = received.filter((m) => m.type === 'hello').length
  socket.terminate()
  await waitForMessage(() => received.filter((m) => m.type === 'hello').length > helloCount, 'reconnect hello')
  check('reconnects by itself after the app drops', true)
} catch (error) {
  failures += 1
  console.error(` FAIL  ${error.stack ?? error}`)
} finally {
  for (const subscription of context.subscriptions) subscription.dispose?.()
  server.close()
  rmSync(home, { recursive: true, force: true })
}

console.log(failures === 0 ? '\nAll extension smoke checks passed.' : `\n${failures} check(s) failed.`)
process.exit(failures === 0 ? 0 : 1)
