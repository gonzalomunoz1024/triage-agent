#!/usr/bin/env node
// Loads the bundled extension with a stand-in for the `vscode` module and drives it the way the
// app does. This checks the bundle, activation, the protocol and the tool loop, for both agents.
// It cannot check Copilot or Claude themselves: Copilot is a scripted model here, and Claude Code
// is the fake command in dist/fake-claude.js. "Triage Bridge: Ping Copilot" and "Ping Claude" on a
// real machine are for that.
import { spawn } from 'node:child_process'
import { createCipheriv, createDecipheriv, createHmac, randomBytes } from 'node:crypto'
import { chmodSync, mkdtempSync, mkdirSync, readdirSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs'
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
const TOKEN = 'smoke-test-token-0123456789abcdef'
writeFileSync(join(home, '.triage-agent', 'bridge-token'), `${TOKEN}\n`)
const workspace = join(home, 'workspace')
mkdirSync(workspace)
writeFileSync(join(workspace, 'marker.txt'), 'in the workspace\n')

// A stand-in for the Claude Code extension's folder, with its own copy of Claude Code inside it:
// here, the fake command. Then a second, older install, and a launcher of the kind a firm sets as
// claudeCode.claudeProcessWrapper.
const fakeClaude = join(here, '../dist/fake-claude.js')
const executable = (file, body) => {
  writeFileSync(file, `#!/bin/sh\n${body}\n`)
  chmodSync(file, 0o755)
  return file
}
const claudeExtension = join(home, 'extensions', 'anthropic.claude-code-9.9.9')
mkdirSync(join(claudeExtension, 'resources', 'native-binary'), { recursive: true })
const bundledClaude = executable(join(claudeExtension, 'resources', 'native-binary', 'claude'), `exec "${process.execPath}" "${fakeClaude}" "$@"`)
const oldClaude = executable(join(home, 'old-claude'), `FAKE_CLAUDE_MODE=old exec "${process.execPath}" "${fakeClaude}" "$@"`)
// a Claude Code from before a prompt could be a message with pictures in it
const plainClaude = executable(join(home, 'plain-claude'), `FAKE_CLAUDE_MODE=no-input-format exec "${process.execPath}" "${fakeClaude}" "$@"`)
const wrapperLog = join(home, 'wrapper.log')
const wrapper = executable(join(home, 'claude-wrapper'), `echo "$1" >> "${wrapperLog}"\nexec "$@"`)
const toolSockets = () => readdirSync(tmpdir()).filter((name) => name.startsWith('tb-')).length
const toolSocketsBefore = toolSockets()

let failures = 0
/** The fake bridge, once it was started: stopped at the end whatever happened. */
let fakeBridge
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
// newer than the API the extension is built against: it has to find this by itself
class LanguageModelDataPart {
  static image(data, mimeType) {
    return Object.assign(new LanguageModelDataPart(), { data, mimeType })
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
const settings = { serverUrl: '', autoConnect: true, preferredModelFamily: '', allowTools: true, claudePath: '', claudeModels: ['claude-test-model'] }
// the Claude Code extension's own settings; the fake command starts out signed out
const claudeSettings = { environmentVariables: [{ name: 'FAKE_CLAUDE_MODE', value: 'signed-out' }], claudeProcessWrapper: '' }
let modelBehaviour = 'tool-then-answer'
const requests = []
const toolInvocations = []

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
    if (modelBehaviour === 'broken') throw new Error('the model is not answering')
    const pictures = messages.flatMap((m) => (Array.isArray(m.content) ? m.content : [])).filter((part) => part instanceof LanguageModelDataPart)
    if (modelBehaviour === 'refuses-pictures' && pictures.length > 0) throw new Error('This model does not support image input')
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
  LanguageModelDataPart,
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
    getConfiguration: (section) => ({ get: (key, fallback) => (section === 'claudeCode' ? claudeSettings : settings)[key] ?? fallback }),
    onDidChangeConfiguration: () => ({ dispose: () => {} }),
    onDidChangeWorkspaceFolders: () => ({ dispose: () => {} }),
    workspaceFolders: [{ uri: { scheme: 'file', fsPath: workspace } }],
  },
  commands: {
    registerCommand: (id, fn) => (commands.set(id, fn), { dispose: () => commands.delete(id) }),
    executeCommand: async (id, ...args) => commands.get(id)?.(...args),
  },
  extensions: {
    getExtension: (id) =>
      id === 'GitHub.copilot-chat'
        ? { packageJSON: { version: '0.99.0' }, isActive: true }
        : id === 'anthropic.claude-code'
          ? { extensionPath: claudeExtension, packageJSON: { version: '9.9.9' }, isActive: true }
          : undefined,
    onDidChange: () => ({ dispose: () => {} }),
  },
  lm: {
    selectChatModels: async (selector) => (!selector || selector.vendor === 'copilot' ? [copilotModel] : []),
    tools: [
      { name: 'run_in_terminal', description: 'Run a command', inputSchema: { type: 'object' }, tags: [] },
      { name: 'copilot_readFile', description: 'Read a file', inputSchema: undefined, tags: ['vscode_codesearch'] },
    ],
    invokeTool: async (name, options) => {
      toolInvocations.push({ name, options })
      if (name === 'run_in_terminal') throw new Error('This tool must be called from a chat request')
      // Copilot's tools answer with a text part or with a rendered prompt tree
      return {
        content: [
          new LanguageModelTextPart(`text of ${options.input.filePath}`),
          { value: { node: { type: 1, children: [{ type: 2, text: 'from a prompt tree' }, { type: 1, children: [{ type: 2, text: 'nested' }] }] } } },
        ],
      }
    },
    onDidChangeChatModels: () => ({ dispose: () => {} }),
  },
}

const originalLoad = Module._load
Module._load = function (request, ...rest) {
  return request === 'vscode' ? vscode : originalLoad.call(this, request, ...rest)
}

// ── a stand-in for the app: pairs with the bridge the way the app does and records its messages ──
// The pairing and the sealing are written out again here, independently of the extension's code.
const hmac = (message) => createHmac('sha256', TOKEN).update(message).digest()
function sealer(key, sendTag, receiveTag) {
  let sent = 0n
  let got = 0n
  const nonce = (tag, counter) => {
    const bytes = Buffer.alloc(12)
    bytes.write(tag, 0, 'ascii')
    bytes.writeBigUInt64BE(counter, 4)
    return bytes
  }
  return {
    seal(text) {
      const iv = nonce(sendTag, sent++)
      const cipher = createCipheriv('aes-256-gcm', key, iv)
      cipher.setAAD(iv)
      const body = Buffer.concat([cipher.update(text, 'utf8'), cipher.final()])
      return Buffer.concat([iv, body, cipher.getAuthTag()]).toString('base64')
    },
    open(frame) {
      const bytes = Buffer.from(frame, 'base64')
      const iv = nonce(receiveTag, got++)
      const decipher = createDecipheriv('aes-256-gcm', key, iv)
      decipher.setAAD(iv)
      decipher.setAuthTag(bytes.subarray(bytes.length - 16))
      return Buffer.concat([decipher.update(bytes.subarray(12, bytes.length - 16)), decipher.final()]).toString('utf8')
    },
  }
}

const server = new WebSocketServer({ port: 0, host: '127.0.0.1' })
await new Promise((resolve) => server.once('listening', resolve))
settings.serverUrl = `ws://127.0.0.1:${server.address().port}/ws/bridge`
const received = []
const rawFrames = []
let socket
let channel
let handshake
let connections = 0
/** honest: the app. impostor: something on the app's port that does not hold the token. */
let serverMode = 'honest'
const closedSockets = new Set()
/** Resolves once the bridge has hung up on this connection, even if that already happened. */
const closed = async (ws) => {
  for (let i = 0; i < 100 && !closedSockets.has(ws); i++) await sleep(50)
  if (!closedSockets.has(ws)) throw new Error('the bridge did not hang up')
}
server.on('connection', (ws, request) => {
  connections += 1
  socket = ws
  const clientNonce = String(request.headers['x-triage-nonce'] ?? '')
  handshake = { authorization: request.headers.authorization, nonce: clientNonce, proof: request.headers['x-triage-proof'] }
  const serverNonce = randomBytes(32).toString('hex')
  const secret = serverMode === 'honest' ? TOKEN : 'a-guess-at-the-token'
  const proof = createHmac('sha256', secret).update(`triage-bridge app v2|${clientNonce}|${serverNonce}`).digest('hex')
  const mine = sealer(hmac(`triage-bridge key v2|${clientNonce}|${serverNonce}`), 's2c:', 'c2s:')
  channel = mine
  ws.on('close', () => closedSockets.add(ws))
  ws.send(JSON.stringify({ type: 'welcome', nonce: serverNonce, proof }))
  ws.on('message', (data) => {
    rawFrames.push(data.toString())
    received.push(JSON.parse(mine.open(data.toString())))
  })
})
/** Sends one message to the bridge, sealed the way the app seals it. */
const send = (message) => socket.send(channel.seal(JSON.stringify(message)))
const waitForMessage = async (predicate, what) => {
  for (let i = 0; i < 100; i++) {
    const found = received.find(predicate)
    if (found) return found
    await sleep(50)
  }
  throw new Error(`timed out waiting for ${what}; got ${JSON.stringify(received)}`)
}

const context = { subscriptions: [], extension: { packageJSON: { version: '0.0.6' } } }
try {
  const extension = require(join(here, '../dist/extension.js'))
  extension.activate(context)
  check('all commands are registered', ['pingCopilot', 'pingClaude', 'reconnect', 'showLog', 'copyDiagnostics', 'menu'].every((c) => commands.has(`triageBridge.${c}`)))

  const hello = await waitForMessage((m) => m.type === 'hello', 'hello')
  check(
    'pairs with a proof and never sends the token itself',
    handshake.authorization === undefined && /^[0-9a-f]{64}$/.test(handshake.nonce) &&
      handshake.proof === hmac(`triage-bridge client v2|${handshake.nonce}`).toString('hex') &&
      !rawFrames.join('').includes(TOKEN),
    JSON.stringify(handshake),
  )
  check('everything after the welcome is sealed', !rawFrames[0].includes('hello') && !rawFrames[0].includes('{'))
  check('hello lists the Copilot models', hello.protocol === 2 && hello.models[0]?.id === 'copilot-gpt-test')
  check('hello describes the environment', hello.environment.vscodeVersion === '1.99.0-smoke' && hello.environment.lmApi === true && hello.environment.toolApi === true && hello.environment.copilotChatExtension?.version === '0.99.0' && hello.environment.claudeCodeExtension?.version === '9.9.9', JSON.stringify(hello.environment))
  const [helloCopilot, helloClaude] = hello.agents
  check('hello lists the agents, Copilot first', hello.agents.length === 2 && helloCopilot.id === 'copilot' && helloCopilot.available === true && helloCopilot.models[0]?.id === 'copilot-gpt-test', JSON.stringify(hello.agents))
  check(
    'Claude Code is found inside the Claude Code extension',
    helloClaude.id === 'claude' && helloClaude.details.source === 'vscode-extension' && helloClaude.details.command === bundledClaude && helloClaude.details.version === '9.9.9-fake',
    JSON.stringify(helloClaude),
  )
  check('and is reported as not signed in, with what to do', helloClaude.available === false && helloClaude.problem.includes('sign in') && helloClaude.details.signedIn === false, JSON.stringify(helloClaude))
  check('hello says that this VS Code can hand a picture to a model', hello.environment.imageApi === true, JSON.stringify(hello.environment.imageApi))
  check('hello names the tools registered in VS Code', JSON.stringify(hello.environment.vscodeTools) === '["copilot_readFile","run_in_terminal"]', JSON.stringify(hello.environment.vscodeTools))

  console.log('prompt with a tool call')
  send({ type: 'prompt', id: 'p1', prompt: 'Why is checkout failing?', tools: [{ name: 'get_pod_logs', description: 'logs', inputSchema: { type: 'object' } }] })
  const call = await waitForMessage((m) => m.type === 'tool_call' && m.id === 'p1', 'tool_call')
  check('forwards the tool call to the app', call.name === 'get_pod_logs' && call.callId === 'call-42' && call.input.pod === 'checkout-1')
  check('offers the tools to the model in auto mode', requests[0].options.tools[0].name === 'get_pod_logs' && requests[0].options.toolMode === 1 && typeof requests[0].options.justification === 'string')
  send({ type: 'tool_result', id: 'p1', callId: 'call-42', content: 'ERROR Connection refused' })
  const done = await waitForMessage((m) => m.type === 'done' && m.id === 'p1', 'done')
  const answer = received.filter((m) => m.type === 'chunk' && m.id === 'p1').map((m) => m.text).join('')
  check('hands the tool result back to the model', answer === 'Let me check the logs. The answer is based on: ERROR Connection refused', answer)
  check('second request carries the assistant tool call and the tool result', requests[1].messages.length === 3 && requests[1].messages[1].role === 'assistant' && requests[1].messages[2].content[0].callId === 'call-42')
  check('done reports the model and one tool round', done.model.name === 'GPT Test' && done.toolRounds === 1)

  console.log('prompt without tools')
  send({ type: 'prompt', id: 'p2', prompt: 'hello', modelId: 'copilot-gpt-test' })
  const done2 = await waitForMessage((m) => m.type === 'done' && m.id === 'p2', 'done p2')
  check('plain prompt completes with no tool rounds', done2.toolRounds === 0)
  send({ type: 'prompt', id: 'p3', prompt: 'hello', modelId: 'missing-model' })
  const missing = await waitForMessage((m) => m.type === 'error' && m.id === 'p3', 'error p3')
  check('unknown model id is reported', missing.code === 'model_not_found')

  console.log('a prompt that carries on a session')
  check('Copilot says it takes the history of a session, Claude does not', helloCopilot.history === true && helloClaude.history !== true, JSON.stringify(hello.agents.map((a) => a.history)))
  const session = [
    { role: 'user', text: "Guidance.\n\nThe user's request:\nWhy is checkout failing?" },
    { role: 'assistant', text: 'Let me check.', calls: [{ callId: 'old-1', name: 'get_pod_logs', input: { pod: 'checkout-1' } }] },
    { role: 'user', results: [{ callId: 'old-1', name: 'get_pod_logs', content: 'ERROR Connection refused' }] },
    { role: 'assistant', text: 'Pricing is down.' },
  ]
  let sentBefore = requests.length
  send({ type: 'prompt', id: 'h1', prompt: 'and since when?', history: [...session, { role: 'user', text: 'that went unanswered' }] })
  await waitForMessage((m) => m.type === 'done' && m.id === 'h1', 'done h1')
  let sent = requests[sentBefore].messages
  check(
    'the model is given the session before the new prompt',
    sent.length === 5 && sent[0].role === 'user' && sent[0].content.startsWith('Guidance.') && sent[1].role === 'assistant' && sent[1].content[0].value === 'Let me check.' && sent[1].content[1].callId === 'old-1' && sent[1].content[1].input.pod === 'checkout-1' && sent[2].role === 'user' && sent[2].content[0].callId === 'old-1' && sent[2].content[0].content[0].value === 'ERROR Connection refused' && sent[3].content[0].value === 'Pricing is down.',
    JSON.stringify(sent),
  )
  check('what the user side says in a row reaches it as one message', sent[4].role === 'user' && sent[4].content === 'that went unanswered\n\nand since when?', JSON.stringify(sent[4]))
  sentBefore = requests.length
  send({ type: 'prompt', id: 'h2', prompt: 'You stopped before finishing.', history: session.slice(0, 3) })
  await waitForMessage((m) => m.type === 'done' && m.id === 'h2', 'done h2')
  sent = requests[sentBefore].messages
  check('words that follow tool results travel with them', sent.length === 3 && sent[2].content.length === 2 && sent[2].content[0].callId === 'old-1' && sent[2].content[1].value === 'You stopped before finishing.', JSON.stringify(sent))
  // ten rounds of 40,000 characters is far more than this model reads
  const long = [session[0]]
  for (let i = 0; i < 10; i++) {
    long.push({ role: 'assistant', calls: [{ callId: `big-${i}`, name: 'get_pod_logs', input: {} }] })
    long.push({ role: 'user', results: [{ callId: `big-${i}`, name: 'get_pod_logs', content: `${i}:` + 'x'.repeat(40_000) }] })
  }
  sentBefore = requests.length
  send({ type: 'prompt', id: 'h3', prompt: 'what now?', history: long })
  await waitForMessage((m) => m.type === 'done' && m.id === 'h3', 'done h3')
  sent = requests[sentBefore].messages
  const sentChars = JSON.stringify(sent).length
  const outputs = sent.flatMap((m) => (Array.isArray(m.content) ? m.content : [])).filter((part) => part instanceof LanguageModelToolResultPart)
  check('a session that outgrew the model is cut down before it is sent', sentChars < 64000 * 3 * 0.75 + 2000, String(sentChars))
  check('the first message and the new prompt are kept, the newest output is whole', sent[0].content.startsWith('Guidance.') && sent.at(-1).content.at(-1).value === 'what now?' && outputs.at(-1).content[0].value.length > 40_000, JSON.stringify(sent).slice(0, 300))
  check('every result still answers a call that is there', outputs.every((result) => sent.some((m) => m.role === 'assistant' && m.content.some((part) => part.callId === result.callId))))
  check('and the oldest output made room', outputs[0].content[0].value.length < 2000, String(outputs[0].content[0].value.length))

  console.log('pictures with a prompt')
  const uploads = join(workspace, 'uploads')
  mkdirSync(uploads)
  const PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3])
  const JPEG = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 4, 5, 6])
  const GIF = Buffer.from('GIF89a and what follows')
  const WEBP = Buffer.concat([Buffer.from('RIFF'), Buffer.from([8, 0, 0, 0]), Buffer.from('WEBPVP8 ')])
  /** A picture the way the app names one: the file it saved, what it took it for, and what the model was told it is called. */
  const picture = (name, bytes, mimeType = 'image/png') => {
    writeFileSync(join(uploads, name), bytes)
    return { path: join(uploads, name), mimeType, name: `uploads/${name}` }
  }
  const png = picture('a.png', PNG)
  // named and announced as a PNG, and a JPEG by its bytes
  const jpeg = picture('b.png', JPEG)
  const gif = picture('c.gif', GIF, 'image/gif')
  const webp = picture('d.webp', WEBP, 'image/webp')
  const tooLarge = picture('huge.png', Buffer.concat([PNG, Buffer.alloc(4 * 1024 * 1024 - PNG.length)]))
  const justUnder = picture('large.png', Buffer.concat([PNG, Buffer.alloc(3.75 * 1024 * 1024 - PNG.length)]))
  const notAPicture = picture('notes.png', Buffer.from('some text, whatever the name says\n'))
  const gonePicture = { path: join(uploads, 'gone.png'), mimeType: 'image/png', name: 'uploads/gone.png' }
  const notShown = (name, reason) => `[The picture uploads/${name} could not be shown to you: ${reason}.]`
  const picturesIn = (message) => (Array.isArray(message.content) ? message.content.filter((part) => part instanceof LanguageModelDataPart) : [])
  const wordsIn = (message) =>
    typeof message.content === 'string' ? message.content : message.content.filter((part) => part instanceof LanguageModelTextPart).map((part) => part.value).join('\n\n')
  const copilotEnd = (id) => waitForMessage((m) => (m.type === 'done' || m.type === 'error') && m.id === id, `the end of ${id}`)

  sentBefore = requests.length
  send({ type: 'prompt', id: 'i1', prompt: 'What is wrong here?', images: [png, jpeg, gif, webp, justUnder, tooLarge, notAPicture, gonePicture] })
  await copilotEnd('i1')
  sent = requests[sentBefore].messages
  let shownParts = picturesIn(sent[0])
  check(
    'each picture reaches the model as a picture, in front of the words',
    sent.length === 1 && shownParts.length === 5 && sent[0].content.length === 6 && sent[0].content.slice(0, 5).every((part) => part instanceof LanguageModelDataPart) && sent[0].content[5].value.startsWith('What is wrong here?'),
    JSON.stringify(sent).slice(0, 400),
  )
  check('what a file is, is read from its first bytes, not from its name or what the app took it for', shownParts.map((part) => part.mimeType).join() === 'image/png,image/jpeg,image/gif,image/webp,image/png', shownParts.map((part) => part.mimeType).join())
  check('and the bytes are the file as it is', Buffer.from(shownParts[0].data).equals(PNG) && Buffer.from(shownParts[3].data).equals(WEBP) && shownParts[4].data.length === 3.75 * 1024 * 1024)
  let words = wordsIn(sent[0])
  check('a picture larger than a model takes is named, with its size', words.includes(notShown('huge.png', 'it is 4.0 MB, and a model takes at most 3.75 MB in one picture')), words)
  check('so is a file that is no picture', words.includes(notShown('notes.png', 'the file is not a PNG, JPEG, GIF or WebP picture')), words)
  check('and one that is no longer there', words.includes(notShown('gone.png', 'the file is no longer there')), words)
  check('each on a line of its own after the words', words === ['What is wrong here?', [notShown('huge.png', 'it is 4.0 MB, and a model takes at most 3.75 MB in one picture'), notShown('notes.png', 'the file is not a PNG, JPEG, GIF or WebP picture'), notShown('gone.png', 'the file is no longer there')].join('\n')].join('\n\n'), words)

  sentBefore = requests.length
  send({ type: 'prompt', id: 'i2', prompt: 'and this one?', history: [{ role: 'user', text: 'Look at this.', images: [png] }, { role: 'assistant', text: 'A login page.' }], images: [gif] })
  await copilotEnd('i2')
  sent = requests[sentBefore].messages
  check(
    'the pictures of earlier messages are shown again, each with its own message',
    sent.length === 3 && picturesIn(sent[0]).map((part) => part.mimeType).join() === 'image/png' && wordsIn(sent[0]) === 'Look at this.' && picturesIn(sent[2]).map((part) => part.mimeType).join() === 'image/gif' && wordsIn(sent[2]) === 'and this one?',
    JSON.stringify(sent).slice(0, 400),
  )
  sentBefore = requests.length
  send({ type: 'prompt', id: 'i2b', prompt: 'the same again', history: [{ role: 'user', text: 'Look at this.', images: [png] }], images: [png] })
  await copilotEnd('i2b')
  sent = requests[sentBefore].messages
  check('a picture attached to what went unanswered travels with the new prompt', sent.length === 1 && picturesIn(sent[0]).length === 2 && wordsIn(sent[0]) === 'Look at this.\n\nthe same again', JSON.stringify(sent).slice(0, 300))

  // an older VS Code: the part of the API that carries a picture is not there
  delete vscode.LanguageModelDataPart
  sentBefore = requests.length
  send({ type: 'prompt', id: 'i3', prompt: 'What is wrong here?', images: [png, gonePicture] })
  await copilotEnd('i3')
  vscode.LanguageModelDataPart = LanguageModelDataPart
  sent = requests[sentBefore].messages
  const noApi = 'this version of VS Code cannot hand a picture to a model'
  check('a VS Code that cannot hand over a picture sends the words, and says so for each picture', sent[0].content === `What is wrong here?\n\n${notShown('a.png', noApi)}\n${notShown('gone.png', noApi)}`, JSON.stringify(sent))

  modelBehaviour = 'refuses-pictures'
  sentBefore = requests.length
  send({ type: 'prompt', id: 'i4', prompt: 'What is wrong here?', images: [png, jpeg], tools: [{ name: 'get_pod_logs', description: 'logs', inputSchema: { type: 'object' } }] })
  const call4 = await waitForMessage((m) => m.type === 'tool_call' && m.id === 'i4', 'tool_call i4')
  send({ type: 'tool_result', id: 'i4', callId: call4.callId, content: 'ERROR Connection refused' })
  const done4 = await copilotEnd('i4')
  const refused = 'this model did not take the request while it carried pictures'
  check(
    'a model that refuses a request with pictures is asked once more without them',
    done4.type === 'done' && requests.length === sentBefore + 3 && picturesIn(requests[sentBefore].messages[0]).length === 2 && picturesIn(requests[sentBefore + 1].messages[0]).length === 0,
    JSON.stringify([done4, requests.length - sentBefore]),
  )
  check('and is told that it was not shown them', requests[sentBefore + 1].messages[0].content === `What is wrong here?\n\n${notShown('a.png', refused)}\n${notShown('b.png', refused)}`, JSON.stringify(requests[sentBefore + 1].messages[0]))
  check('they stay out for the rest of the run', picturesIn(requests[sentBefore + 2].messages[0]).length === 0 && requests[sentBefore + 2].messages[0].content.includes(notShown('a.png', refused)), JSON.stringify(requests[sentBefore + 2].messages[0]))
  check('nothing of the refused request was shown to the person', received.filter((m) => m.type === 'chunk' && m.id === 'i4').map((m) => m.text).join('') === 'Let me check the logs. The answer is based on: ERROR Connection refused')

  modelBehaviour = 'broken'
  sentBefore = requests.length
  send({ type: 'prompt', id: 'i5', prompt: 'What is wrong here?', images: [png] })
  const failed5 = await copilotEnd('i5')
  check('a failure that is still there without the pictures is reported as it is', failed5.type === 'error' && failed5.message.includes('the model is not answering') && requests.length === sentBefore + 2 && picturesIn(requests[sentBefore + 1].messages[0]).length === 0, JSON.stringify([failed5, requests.length - sentBefore]))
  sentBefore = requests.length
  send({ type: 'prompt', id: 'i6', prompt: 'What is wrong here?' })
  await copilotEnd('i6')
  check('a request without pictures is not sent a second time', requests.length === sentBefore + 1, String(requests.length - sentBefore))
  modelBehaviour = 'tool-then-answer'

  // 33 pictures count as more than this model reads: 6,000 characters each against about 144,000
  const album = []
  for (let i = 0; i < 10; i++) {
    album.push({ role: 'user', text: `message ${i}`, images: [png, jpeg, gif] })
    album.push({ role: 'assistant', text: `reply ${i}` })
  }
  sentBefore = requests.length
  send({ type: 'prompt', id: 'i7', prompt: 'and now?', history: album, images: [png, jpeg, gif] })
  await copilotEnd('i7')
  sent = requests[sentBefore].messages
  const carried = sent.reduce((count, message) => count + picturesIn(message).length, 0)
  check('pictures count against what the model can read', carried === 21, String(carried))
  check(
    'the pictures of the oldest messages are left out first, and their message says so',
    picturesIn(sent[0]).length === 0 && wordsIn(sent[0]).startsWith('message 0\n\n[The picture uploads/a.png is no longer shown to you, to save space.') && picturesIn(sent[6]).length === 0 && picturesIn(sent[8]).length === 3,
    JSON.stringify(sent.map((message) => picturesIn(message).length)),
  )
  check('nothing that was said is left out, and the newest pictures are whole', sent.length === 21 && sent.every((message, at) => at % 2 === 1 || wordsIn(message).includes(at === 20 ? 'and now?' : `message ${at / 2}`)) && picturesIn(sent.at(-1)).length === 3, String(sent.length))

  console.log('tool round budget')
  const oneTool = [{ name: 'run_oc', description: 'oc', inputSchema: { type: 'object' } }]
  const answerCalls = (id) => {
    const seen = new Set()
    return setInterval(() => {
      for (const m of received) {
        if (m.type === 'tool_call' && m.id === id && !seen.has(m.callId)) {
          seen.add(m.callId)
          send({ type: 'tool_result', id, callId: m.callId, content: 'pods listed' })
        }
      }
    }, 10)
  }
  modelBehaviour = 'always-tools'
  let answering = answerCalls('p6')
  send({ type: 'prompt', id: 'p6', prompt: 'investigate', tools: oneTool, maxToolRounds: 3 })
  const done6 = await waitForMessage((m) => (m.type === 'done' || m.type === 'error') && m.id === 'p6', 'done p6')
  clearInterval(answering)
  const calls6 = received.filter((m) => m.type === 'tool_call' && m.id === 'p6').length
  check('runs exactly the number of tool rounds the app allows', done6.type === 'done' && done6.toolRounds === 3 && calls6 === 3, JSON.stringify({ done6, calls6 }))
  const answer6 = received.filter((m) => m.type === 'chunk' && m.id === 'p6').map((m) => m.text).join('')
  check('lets the model conclude when the rounds run out', answer6.includes('based on: Not run: the limit of 3 tool rounds'), answer6)

  modelBehaviour = 'ignores-the-limit'
  answering = answerCalls('p7')
  send({ type: 'prompt', id: 'p7', prompt: 'investigate', tools: oneTool, maxToolRounds: 2 })
  const failed7 = await waitForMessage((m) => (m.type === 'done' || m.type === 'error') && m.id === 'p7', 'error p7')
  clearInterval(answering)
  check('fails a model that keeps asking after the limit', failed7.type === 'error' && failed7.code === 'too_many_tool_rounds' && received.filter((m) => m.type === 'tool_call' && m.id === 'p7').length === 2, JSON.stringify(failed7))

  console.log('tools the bridge runs for the app')
  const listed = await waitForMessage((m) => m.type === 'tools', 'tools')
  check(
    'lists its command tool first, then the tools registered in VS Code',
    listed.tools.map((t) => `${t.name}:${t.source}`).join() === 'triage_run_command:bridge,run_in_terminal:vscode,copilot_readFile:vscode',
    JSON.stringify(listed.tools.map((t) => t.name)),
  )
  check('the command tool says where it runs', listed.tools[0].description.includes(workspace) && listed.tools[0].inputSchema.required[0] === 'command')
  check('a tool without a schema still gets one', listed.tools[2].inputSchema?.type === 'object')

  modelBehaviour = 'tool-then-answer'
  const commandTool = [{ name: 'triage_run_command', description: 'run', inputSchema: { type: 'object' } }]
  const invoke = async (id, callId, name, input) => {
    send({ type: 'invoke_tool', id, callId, name, input })
    return waitForMessage((m) => m.type === 'tool_output' && m.id === id && m.callId === callId, `tool_output ${callId}`)
  }
  send({ type: 'prompt', id: 'p8', prompt: 'look around', tools: commandTool })
  await waitForMessage((m) => m.type === 'tool_call' && m.id === 'p8', 'tool_call p8')

  const ran = await invoke('p8', 'c3', 'triage_run_command', { command: 'echo smoke-$((40+2)) && cat marker.txt' })
  check('runs a command in the workspace folder', ran.failed === false && ran.content.includes('smoke-42') && ran.content.includes('in the workspace'), JSON.stringify(ran))
  check('the result starts with the command', ran.content.startsWith('$ echo smoke-'))
  const exit3 = await invoke('p8', 'c4', 'triage_run_command', { command: 'echo before; exit 3' })
  check('a failing command is reported with its exit code', exit3.failed === true && exit3.content.includes('before') && exit3.content.includes('[exit code 3]'), JSON.stringify(exit3))
  const slow = await invoke('p8', 'c5', 'triage_run_command', { command: 'sleep 30', timeoutSeconds: 1 })
  check('a command that runs too long is stopped', slow.failed === true && slow.content.includes('still running after 1 seconds'), JSON.stringify(slow))
  const elsewhere = await invoke('p8', 'c6', 'triage_run_command', { command: 'pwd', cwd: '..' })
  check('cwd can point somewhere else', elsewhere.failed === false && elsewhere.content.includes(realpathSync(home)), JSON.stringify(elsewhere))
  const noCommand = await invoke('p8', 'c7', 'triage_run_command', {})
  check('an empty command is refused', noCommand.failed === true)

  const read = await invoke('p8', 'c8', 'copilot_readFile', { filePath: 'pom.xml' })
  check("runs one of VS Code's tools and flattens its answer", read.failed === false && read.content === 'text of pom.xml\nfrom a prompt tree\nnested', JSON.stringify(read))
  check('passes the input and no chat token to VS Code', toolInvocations.at(-1).options.input.filePath === 'pom.xml' && toolInvocations.at(-1).options.toolInvocationToken === undefined)
  const chatOnly = await invoke('p8', 'c9', 'run_in_terminal', { command: 'ls' })
  check("reports a VS Code tool that refuses, with VS Code's reason", chatOnly.failed === true && chatOnly.content.includes('must be called from a chat request') && chatOnly.content.includes('triage_run_command'), JSON.stringify(chatOnly))
  const unknownTool = await invoke('p8', 'c10', 'no_such_tool', {})
  check('an unknown tool is reported', unknownTool.failed === true && unknownTool.content.includes('no tool named'))
  const noRun = await invoke('gone', 'c11', 'triage_run_command', { command: 'echo should-not-run' })
  check('a tool call for a prompt that is not running is refused', noRun.failed === true && !noRun.content.includes('should-not-run'))

  settings.allowTools = false
  const switchedOff = await invoke('p8', 'c12', 'triage_run_command', { command: 'echo should-not-run' })
  check('the VS Code setting switches tools off', switchedOff.failed === true && switchedOff.content.includes('triageBridge.allowTools'))
  const before = received.filter((m) => m.type === 'tools').length
  send({ type: 'list_tools' })
  await waitForMessage(() => received.filter((m) => m.type === 'tools').length > before, 'tools after list_tools')
  check('and then no tools are listed', received.filter((m) => m.type === 'tools').at(-1).tools.length === 0)
  settings.allowTools = true

  send({ type: 'tool_result', id: 'p8', callId: 'call-42', content: 'all good' })
  await waitForMessage((m) => m.type === 'done' && m.id === 'p8', 'done p8')
  check('the prompt finishes after its tool work', true)

  // ── Claude: the same protocol, with Claude Code (the fake command) behind it ──────────────
  console.log('Claude: where it stands')
  /** Asks the bridge for its agents again and returns what it says about Claude. */
  const claudeNow = async () => {
    const before = received.filter((m) => m.type === 'agents').length
    send({ type: 'list_agents' })
    await waitForMessage(() => received.filter((m) => m.type === 'agents').length > before, 'agents after list_agents')
    return received.filter((m) => m.type === 'agents').at(-1).agents.find((agent) => agent.id === 'claude')
  }
  const finished = (id) => waitForMessage((m) => (m.type === 'done' || m.type === 'error') && m.id === id, `the end of ${id}`)
  const answerOf = (id) => received.filter((m) => m.type === 'chunk' && m.id === id).map((m) => m.text).join('')
  const callsOf = (id) => received.filter((m) => m.type === 'tool_call' && m.id === id)
  const ocTool = [{ name: 'run_oc', description: 'oc', inputSchema: { type: 'object', properties: { args: { type: 'array', items: { type: 'string' } } } } }]

  send({ type: 'prompt', id: 'c0', agent: 'claude', prompt: 'hello' })
  const signedOut = await finished('c0')
  check('a prompt while signed out says so', signedOut.type === 'error' && signedOut.code === 'claude_not_signed_in' && signedOut.message.includes('sign in'), JSON.stringify(signedOut))

  claudeSettings.environmentVariables = []
  const signedIn = await claudeNow()
  check('after signing in it is available, with no restart', signedIn.available === true && signedIn.problem === undefined && signedIn.details.signedIn === true, JSON.stringify(signedIn))
  check('offers the standard models and the ones from the setting', signedIn.models.map((m) => m.id).join() === 'opus,sonnet,haiku,claude-test-model', JSON.stringify(signedIn.models))
  check('the legacy model list is still only Copilot', received.filter((m) => m.type === 'models').at(-1).models.map((m) => m.id).join() === 'copilot-gpt-test')

  console.log('Claude: prompt without tools')
  send({ type: 'prompt', id: 'c1', agent: 'claude', prompt: 'hello there' })
  const claudeDone1 = await finished('c1')
  check('answers through Claude Code', claudeDone1.type === 'done' && answerOf('c1').startsWith('This is the fake Claude Code answering "hello there"'), JSON.stringify([claudeDone1, answerOf('c1')]))
  check('done names the model and the conversation', claudeDone1.model?.name === 'Claude Code · fake-claude-sonnet' && claudeDone1.toolRounds === 0 && /^[0-9a-f-]{36}$/.test(claudeDone1.session ?? ''), JSON.stringify(claudeDone1))

  send({ type: 'prompt', id: 'c1b', agent: 'claude', prompt: 'and again', session: claudeDone1.session })
  const claudeResumed = await finished('c1b')
  check('a later prompt can continue the same conversation', claudeResumed.type === 'done' && claudeResumed.session === claudeDone1.session && answerOf('c1b').endsWith('This continues an earlier conversation.'), JSON.stringify([claudeResumed, answerOf('c1b')]))
  send({ type: 'prompt', id: 'c1c', agent: 'claude', prompt: 'and again', session: 'missing-conversation' })
  const claudeForgotten = await finished('c1c')
  check('a conversation Claude Code no longer has is reported as that', claudeForgotten.type === 'error' && claudeForgotten.code === 'session_not_found', JSON.stringify(claudeForgotten))

  console.log('Claude: prompt with a tool call')
  send({ type: 'prompt', id: 'c2', agent: 'claude', modelId: 'opus', prompt: 'Why is checkout failing?', tools: ocTool })
  const claudeCall = await waitForMessage((m) => m.type === 'tool_call' && m.id === 'c2', 'tool_call c2')
  check("forwards Claude's tool call to the app under the tool's own name", claudeCall.name === 'run_oc' && claudeCall.callId === 'toolu_fake_1' && claudeCall.input.args.join(' ') === 'get pods -n demo', JSON.stringify(claudeCall))
  send({ type: 'tool_result', id: 'c2', callId: claudeCall.callId, content: 'checkout-7d9f8b6c5-x2x7q 0/1 CrashLoopBackOff' })
  const claudeCall2 = await waitForMessage((m) => m.type === 'tool_call' && m.id === 'c2' && m.callId === 'toolu_fake_2', 'second tool_call c2')
  send({ type: 'tool_result', id: 'c2', callId: claudeCall2.callId, content: 'ERROR Connection refused to db:5432' })
  const claudeDone2 = await finished('c2')
  check('hands the tool results back to Claude', claudeDone2.type === 'done' && answerOf('c2').includes('The pod log shows: ERROR Connection refused to db:5432'), answerOf('c2'))
  check('done reports the chosen model and two tool rounds', claudeDone2.model?.name === 'Claude Code · fake-claude-opus' && claudeDone2.toolRounds === 2, JSON.stringify(claudeDone2))

  send({ type: 'prompt', id: 'c3', agent: 'claude', modelId: 'no-such-model', prompt: 'hello' })
  const claudeMissing = await finished('c3')
  check('a model Claude does not have is reported', claudeMissing.type === 'error' && claudeMissing.code === 'model_not_found', JSON.stringify(claudeMissing))

  console.log('Claude: tool round budget')
  answering = answerCalls('c4')
  send({ type: 'prompt', id: 'c4', agent: 'claude', prompt: 'investigate', tools: ocTool, maxToolRounds: 1 })
  const claudeDone4 = await finished('c4')
  clearInterval(answering)
  check('runs exactly the number of tool rounds the app allows', claudeDone4.type === 'done' && claudeDone4.toolRounds === 1 && callsOf('c4').length === 1, JSON.stringify({ claudeDone4, calls: callsOf('c4').length }))
  check('lets Claude conclude when the rounds run out', answerOf('c4').includes('Not run: the limit of 1 tool rounds'), answerOf('c4'))
  answering = answerCalls('c5')
  send({ type: 'prompt', id: 'c5', agent: 'claude', prompt: 'investigate, then delete the pod', tools: ocTool, maxToolRounds: 1 })
  const claudeFailed5 = await finished('c5')
  clearInterval(answering)
  check('fails a Claude that keeps asking after the limit', claudeFailed5.type === 'error' && claudeFailed5.code === 'too_many_tool_rounds' && callsOf('c5').length === 1, JSON.stringify(claudeFailed5))

  console.log('Claude: only the app decides what runs')
  answering = answerCalls('c6')
  send({ type: 'prompt', id: 'c6', agent: 'claude', prompt: 'ask for a permission', tools: [{ name: 'get_pod_logs', description: 'logs', inputSchema: { type: 'object' } }] })
  const claudeDone6 = await finished('c6')
  clearInterval(answering)
  check("refuses when Claude Code asks to run something of its own", claudeDone6.type === 'done' && answerOf('c6').includes('"behavior":"deny"') && answerOf('c6').includes('only the tools offered by the Triage Agent app'), answerOf('c6'))
  check('and the app is asked about nothing but its own tool', callsOf('c6').length === 1 && callsOf('c6')[0].name === 'get_pod_logs', JSON.stringify(callsOf('c6')))

  console.log("Claude: an organization's MCP policy")
  // the object form of claudeCode.environmentVariables
  claudeSettings.environmentVariables = { FAKE_CLAUDE_MODE: 'mcp-blocked' }
  send({ type: 'prompt', id: 'c7', agent: 'claude', prompt: 'investigate', tools: ocTool })
  const blocked = await finished('c7')
  check('a policy that refuses the tool server is named as that', blocked.type === 'error' && blocked.code === 'claude_tools_blocked' && blocked.message.includes('enterprise MCP config') && callsOf('c7').length === 0, JSON.stringify(blocked))
  send({ type: 'prompt', id: 'c8', agent: 'claude', prompt: 'hello' })
  check('and chat without tools still works under it', (await finished('c8')).type === 'done')
  claudeSettings.environmentVariables = { FAKE_CLAUDE_MODE: 'mcp-failed' }
  send({ type: 'prompt', id: 'c9', agent: 'claude', prompt: 'investigate', tools: ocTool })
  const notLoaded = await finished('c9')
  check('a tool server that does not load fails the run instead of answering blind', notLoaded.type === 'error' && notLoaded.code === 'claude_tools_blocked' && notLoaded.message.includes('failed') && answerOf('c9') === '', JSON.stringify(notLoaded))
  claudeSettings.environmentVariables = []

  console.log('Claude: cancel')
  send({ type: 'prompt', id: 'c10', agent: 'claude', prompt: 'investigate', tools: ocTool })
  await waitForMessage((m) => m.type === 'tool_call' && m.id === 'c10', 'tool_call c10')
  send({ type: 'cancel', id: 'c10' })
  const claudeCancelled = await finished('c10')
  check('cancel stops Claude Code in the middle of a tool call', claudeCancelled.type === 'error' && claudeCancelled.code === 'cancelled', JSON.stringify(claudeCancelled))

  console.log('Claude: pictures with a prompt')
  send({ type: 'prompt', id: 'ci1', agent: 'claude', prompt: 'What is wrong here?', images: [png, jpeg, tooLarge, gonePicture] })
  const claudePictures = await finished('ci1')
  check(
    'Claude is handed the pictures inside the message, and told which ones it is not shown',
    claudePictures.type === 'done' &&
      answerOf('ci1').startsWith('I was shown 2 pictures: image/png, image/jpeg. I could not be shown uploads/huge.png: it is 4.0 MB, and a model takes at most 3.75 MB in one picture. I could not be shown uploads/gone.png: the file is no longer there. This is the fake Claude Code answering "What is wrong here?"'),
    JSON.stringify([claudePictures, answerOf('ci1')]),
  )
  send({ type: 'prompt', id: 'ci2', agent: 'claude', prompt: 'and this one?', session: claudeDone1.session, images: [gif] })
  const claudeResumedPictures = await finished('ci2')
  check('also in a conversation that is carried on', claudeResumedPictures.type === 'done' && claudeResumedPictures.session === claudeDone1.session && answerOf('ci2').startsWith('I was shown 1 picture: image/gif. This is the fake Claude Code answering "and this one?"') && answerOf('ci2').endsWith('This continues an earlier conversation.'), answerOf('ci2'))
  answering = answerCalls('ci3')
  send({ type: 'prompt', id: 'ci3', agent: 'claude', prompt: 'Why is checkout failing?', tools: ocTool, images: [webp] })
  const claudeToolsPictures = await finished('ci3')
  clearInterval(answering)
  check("and together with the app's tools", claudeToolsPictures.type === 'done' && claudeToolsPictures.toolRounds === 2 && answerOf('ci3').startsWith('I was shown 1 picture: image/webp. This is the fake Claude Code answering ') && answerOf('ci3').includes('The tools returned: pods listed'), JSON.stringify([claudeToolsPictures, answerOf('ci3')]))
  send({ type: 'prompt', id: 'ci4', agent: 'claude', prompt: 'What is wrong here?', images: [notAPicture, gonePicture] })
  const claudeNoPictures = await finished('ci4')
  check('with no picture that can be shown, the prompt goes as words', claudeNoPictures.type === 'done' && answerOf('ci4').startsWith('I could not be shown uploads/notes.png: the file is not a PNG, JPEG, GIF or WebP picture. I could not be shown uploads/gone.png: the file is no longer there. This is the fake Claude Code'), answerOf('ci4'))

  // the stand-in for an older Claude Code refuses to start when it is passed --input-format
  settings.claudePath = plainClaude
  const plain = await claudeNow()
  send({ type: 'prompt', id: 'ci5', agent: 'claude', prompt: 'What is wrong here?', images: [png, gonePicture] })
  const claudePlain = await finished('ci5')
  check(
    'a Claude Code that cannot be handed a picture gets the words, and is told so for each picture',
    plain.available === true && claudePlain.type === 'done' &&
      answerOf('ci5').startsWith('I could not be shown uploads/a.png: this Claude Code cannot be handed a picture; updating the Claude Code extension should fix that. I could not be shown uploads/gone.png: the file is no longer there. This is the fake Claude Code answering "What is wrong here?"'),
    JSON.stringify([plain, claudePlain, answerOf('ci5')]),
  )
  settings.claudePath = ''
  await claudeNow()

  console.log('Claude: other installs')
  claudeSettings.claudeProcessWrapper = wrapper
  const wrapped = await claudeNow()
  check("goes through the launcher set in the Claude Code extension's settings", wrapped.available === true && wrapped.details.command === `${wrapper} ${bundledClaude}`, JSON.stringify(wrapped))
  send({ type: 'prompt', id: 'c11', agent: 'claude', prompt: 'hello' })
  check('and runs through it', (await finished('c11')).type === 'done' && readFileSync(wrapperLog, 'utf8').includes(bundledClaude))
  claudeSettings.claudeProcessWrapper = ''

  settings.claudePath = oldClaude
  const old = await claudeNow()
  check('the claudePath setting wins, and a Claude Code that is too old is named as that', old.available === false && old.details.source === 'setting' && old.problem.includes('too old'), JSON.stringify(old))
  settings.claudePath = join(home, 'no-claude-here')
  const gone = await claudeNow()
  check('a path with nothing at it is reported', gone.available === false && gone.problem.includes('did not start'), JSON.stringify(gone))
  send({ type: 'prompt', id: 'c12', agent: 'claude', prompt: 'hello' })
  const notFound = await finished('c12')
  check('and a prompt to it fails with claude_not_found', notFound.type === 'error' && notFound.code === 'claude_not_found', JSON.stringify(notFound))
  settings.claudePath = ''
  check('back to the bundled one', (await claudeNow()).available === true)

  send({ type: 'prompt', id: 'c13', agent: 'devin', prompt: 'hello' })
  const unknownAgent = await finished('c13')
  check('an agent this bridge does not have is reported', unknownAgent.type === 'error' && unknownAgent.code === 'agent_unknown', JSON.stringify(unknownAgent))

  await commands.get('triageBridge.pingClaude')()
  check('Ping Claude reports the answer and the model', shown.info.some((m) => m.startsWith('Claude answered') && m.includes('Claude Code · fake-claude-sonnet')), JSON.stringify(shown.info))
  await sleep(200)
  check('no tool socket is left behind', toolSockets() === toolSocketsBefore, `${toolSockets()} vs ${toolSocketsBefore}`)
  check('a failed Claude run does not offer the Copilot consent prompt', shown.warning.length === 0, JSON.stringify(shown.warning))

  console.log('consent not granted')
  modelBehaviour = 'no-permission'
  send({ type: 'prompt', id: 'p4', prompt: 'hello' })
  const denied = await waitForMessage((m) => m.type === 'error' && m.id === 'p4', 'error p4')
  check('reports no_permission with what to do', denied.code === 'no_permission' && denied.message.includes('Ping Copilot'))
  await sleep(50)
  check('offers the Ping Copilot action in VS Code', shown.warning.length === 1 && shown.warning[0].includes('Triage Bridge'))

  console.log('cancel')
  modelBehaviour = 'hang'
  send({ type: 'prompt', id: 'p5', prompt: 'hello' })
  await sleep(100)
  send({ type: 'cancel', id: 'p5' })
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

  console.log('something else on the app port')
  // a frame the app did not seal for this moment: here, one of the bridge's own frames sent back
  const framesBefore = received.length
  const tampered = socket
  tampered.send(rawFrames.at(-1))
  await closed(tampered)
  check('hangs up on a frame the app did not seal', received.length === framesBefore)

  serverMode = 'impostor'
  const seenBefore = connections
  const frameCount = rawFrames.length
  for (let i = 0; i < 100 && connections === seenBefore; i++) await sleep(50)
  const impostorSocket = socket
  await closed(impostorSocket)
  check('hangs up on a listener that cannot prove it holds the token', connections > seenBefore && rawFrames.length === frameCount, `${connections} ${rawFrames.length}`)
  check('and told it nothing: no hello, no models, no tools', rawFrames.length === frameCount)

  serverMode = 'honest'
  const hellos = received.filter((m) => m.type === 'hello').length
  await commands.get('triageBridge.reconnect')()
  await waitForMessage(() => received.filter((m) => m.type === 'hello').length > hellos, 'hello after the real app is back')
  check('pairs again when the real app is back', true)

  // ── the fake bridge: what the app's end to end script talks to in place of all of the above ──
  console.log('the fake bridge and pictures')
  const fakeApp = new WebSocketServer({ port: 0, host: '127.0.0.1' })
  await new Promise((resolve) => fakeApp.once('listening', resolve))
  const fakeSaid = []
  let toFake
  fakeApp.on('connection', (ws, request) => {
    const clientNonce = String(request.headers['x-triage-nonce'] ?? '')
    const serverNonce = randomBytes(32).toString('hex')
    const proof = createHmac('sha256', TOKEN).update(`triage-bridge app v2|${clientNonce}|${serverNonce}`).digest('hex')
    const mine = sealer(hmac(`triage-bridge key v2|${clientNonce}|${serverNonce}`), 's2c:', 'c2s:')
    ws.send(JSON.stringify({ type: 'welcome', nonce: serverNonce, proof }))
    ws.on('message', (data) => fakeSaid.push(JSON.parse(mine.open(data.toString()))))
    toFake = (message) => ws.send(mine.seal(JSON.stringify(message)))
  })
  fakeBridge = spawn(process.execPath, [join(here, '../dist/fake-bridge.js'), `ws://127.0.0.1:${fakeApp.address().port}/ws/bridge`], {
    env: { ...process.env, TRIAGE_BRIDGE_TOKEN_FILE: join(home, '.triage-agent', 'bridge-token'), TRIAGE_FAKE_FOLDER: workspace, FAKE_CLAUDE_MODE: '' },
    stdio: 'ignore',
  })
  const fakeEnd = async (id) => {
    for (let i = 0; i < 200; i++) {
      const found = fakeSaid.find((m) => (m.type === 'done' || m.type === 'error') && m.id === id)
      if (found) return found
      await sleep(50)
    }
    throw new Error(`timed out waiting for the fake bridge to end ${id}; got ${JSON.stringify(fakeSaid.slice(-5))}`)
  }
  const fakeAnswer = (id) => fakeSaid.filter((m) => m.type === 'chunk' && m.id === id).map((m) => m.text).join('')
  for (let i = 0; i < 100 && !fakeSaid.some((m) => m.type === 'hello'); i++) await sleep(50)
  check('the fake bridge says it can hand over pictures', fakeSaid.find((m) => m.type === 'hello')?.environment.imageApi === true)
  // the words as the app sends them: what the person typed, then its note that names the pictures
  const appNote = (names) =>
    `\n\n[Attached pictures]\nThe person attached ${names.length} pictures to this message. They are saved in the triage folder:\n${names.map((name) => `- uploads/${name}\n`).join('')}You are shown them with this message when your model takes pictures. If you cannot see them, say so plainly and do not guess what they show.`
  const said = `What is wrong here?${appNote(['a.png', 'b.png', 'gone.png'])}`
  toFake({ type: 'prompt', id: 'f1', prompt: said, images: [png, jpeg, gonePicture] })
  const fake1 = await fakeEnd('f1')
  check(
    'its scripted model reads the files and says what it was shown',
    fake1.type === 'done' && fakeAnswer('f1').startsWith('I was shown 2 pictures: image/png, image/jpeg. I could not be shown uploads/gone.png: the file is no longer there. This is the fake bridge answering "What is wrong here?".'),
    JSON.stringify([fake1, fakeAnswer('f1')]),
  )
  const earlier = [{ role: 'user', text: said, images: [png, jpeg, gonePicture] }, { role: 'assistant', text: fakeAnswer('f1') }]
  toFake({ type: 'prompt', id: 'f2', prompt: 'and now?', history: earlier })
  await fakeEnd('f2')
  check('in a follow-up it says that the earlier pictures came along', fakeAnswer('f2').startsWith('Earlier pictures still shown to me: 2. This is the fake bridge answering "and now?".'), fakeAnswer('f2'))
  toFake({ type: 'prompt', id: 'f3', prompt: 'You stopped before finishing. Carry on.', history: earlier })
  await fakeEnd('f3')
  check('its one-word reply to a nudge stays one word', fakeAnswer('f3') === 'DONE', fakeAnswer('f3'))
  toFake({ type: 'prompt', id: 'f4', prompt: 'What is wrong here?' })
  await fakeEnd('f4')
  check('and a prompt without pictures is answered as before', fakeAnswer('f4').startsWith('This is the fake bridge answering "What is wrong here?".'), fakeAnswer('f4'))
  toFake({ type: 'prompt', id: 'f5', agent: 'claude', prompt: said, images: [png, jpeg, gonePicture] })
  const fake5 = await fakeEnd('f5')
  check(
    'its Claude is handed the pictures through the real gateway and the fake command',
    fake5.type === 'done' && fakeAnswer('f5').startsWith('I was shown 2 pictures: image/png, image/jpeg. I could not be shown uploads/gone.png: the file is no longer there. This is the fake Claude Code answering "What is wrong here?".'),
    JSON.stringify([fake5, fakeAnswer('f5')]),
  )
  fakeApp.close()
} catch (error) {
  failures += 1
  console.error(` FAIL  ${error.stack ?? error}`)
} finally {
  for (const subscription of context.subscriptions) subscription.dispose?.()
  fakeBridge?.kill()
  server.close()
  rmSync(home, { recursive: true, force: true })
}

console.log(failures === 0 ? '\nAll extension smoke checks passed.' : `\n${failures} check(s) failed.`)
process.exit(failures === 0 ? 0 : 1)
