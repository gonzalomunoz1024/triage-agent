#!/usr/bin/env node
// End-to-end check of the bridge path without VS Code:
//   UI (this script) → backend jar → /ws/bridge → fake bridge (real BridgeClient, fake model) → back.
// Needs: backend/target/triage-agent-*.jar and triage-bridge/dist/fake-bridge.js (run scripts/build.sh).
import { spawn } from 'node:child_process'
import { mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const require = createRequire(join(root, 'triage-bridge/package.json'))
const WebSocket = require('ws')

const port = 18000 + Math.floor(Math.random() * 1000)
const base = `http://127.0.0.1:${port}`
const home = mkdtempSync(join(tmpdir(), 'triage-e2e-'))
const tokenFile = join(home, 'bridge-token')
const jarDir = join(root, 'backend/target')
const jar = readdirSync(jarDir).find((f) => /^triage-agent-.*\.jar$/.test(f))
if (!jar) throw new Error('backend jar not found; run scripts/build.sh first')

const children = []
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
let failures = 0
const check = (name, ok, detail = '') => {
  console.log(`${ok ? '  ok  ' : ' FAIL '} ${name}${ok ? '' : `  ${detail}`}`)
  if (!ok) failures += 1
}

function start(cmd, args, env = {}) {
  const child = spawn(cmd, args, { env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] })
  child.output = ''
  child.stdout.on('data', (d) => (child.output += d))
  child.stderr.on('data', (d) => (child.output += d))
  children.push(child)
  return child
}

const startFakeBridge = () =>
  start('node', [join(root, 'triage-bridge/dist/fake-bridge.js'), `ws://127.0.0.1:${port}/ws/bridge`], {
    TRIAGE_BRIDGE_TOKEN_FILE: tokenFile,
  })

const status = async () => (await fetch(`${base}/v1/bridge/status`)).json()

async function waitFor(what, predicate, timeoutMs = 30_000) {
  const deadline = Date.now() + timeoutMs
  for (;;) {
    try {
      const value = await predicate()
      if (value) return value
    } catch {
      /* not ready yet */
    }
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`)
    await sleep(200)
  }
}

/** Opens a WebSocket and resolves with how the handshake ended: 'open' or the HTTP status. */
function handshake(path, headers) {
  return new Promise((resolve) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}${path}`, { headers })
    ws.on('open', () => {
      ws.close()
      resolve('open')
    })
    ws.on('unexpected-response', (_req, res) => {
      res.resume()
      resolve(res.statusCode)
    })
    ws.on('error', (e) => resolve(`error: ${e.message}`))
  })
}

async function prompt(body) {
  const res = await fetch(`${base}/v1/prompts`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  })
  if (res.status !== 202) return { status: res.status, body: await res.json(), events: [] }
  const { id } = await res.json()
  return { status: 202, id, events: await follow(id) }
}

function follow(id) {
  return new Promise((resolve, reject) => {
    const events = []
    const ws = new WebSocket(`ws://127.0.0.1:${port}/ws/prompts/${id}`)
    ws.on('message', (data) => events.push(JSON.parse(data.toString())))
    ws.on('close', () => resolve(events))
    ws.on('error', reject)
  })
}

const types = (events) => events.map((e) => e.type)
const text = (events) => events.filter((e) => e.type === 'chunk').map((e) => e.text).join('')

try {
  start('java', ['-jar', join(jarDir, jar), `--server.port=${port}`, `--triage.home=${home}`])
  await waitFor('backend to start', async () => (await fetch(`${base}/v1/bridge/status`)).ok, 60_000)

  console.log('before the bridge connects')
  const offline = await status()
  check('status reports not connected', offline.connected === false && offline.pairingTokenFile === tokenFile)
  const refused = await prompt({ prompt: 'hello' })
  check('prompt is refused with 409', refused.status === 409, JSON.stringify(refused))

  console.log('access control')
  const token = readFileSync(tokenFile, 'utf8').trim()
  check('bridge socket without token is 401', (await handshake('/ws/bridge', {})) === 401)
  check('bridge socket with wrong token is 401', (await handshake('/ws/bridge', { Authorization: 'Bearer nope' })) === 401)
  check(
    'bridge socket from a browser origin is 403 even with the token',
    (await handshake('/ws/bridge', { Authorization: `Bearer ${token}`, Origin: 'http://localhost:3000' })) === 403,
  )
  check('prompt socket from a foreign origin is 403', (await handshake('/ws/prompts/x', { Origin: 'https://evil.example' })) === 403)
  check('prompt socket from the UI origin opens', (await handshake('/ws/prompts/x', { Origin: `http://localhost:${port}` })) === 'open')
  // fetch() refuses to override Host, so send the spoofed Host with a raw request
  const spoofed = await new Promise((resolve) => {
    require('node:http')
      .get({ host: '127.0.0.1', port, path: '/v1/bridge/status', headers: { Host: 'evil.example' } }, (res) => {
        res.resume()
        resolve(res.statusCode)
      })
      .on('error', (e) => resolve(`error: ${e.message}`))
  })
  check('request with a non-loopback Host is 403', spoofed === 403, String(spoofed))
  const crossSite = await fetch(`${base}/v1/prompts`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Origin: 'https://evil.example' },
    body: '{"prompt":"x"}',
  })
  check('POST from a foreign origin is 403', crossSite.status === 403, String(crossSite.status))

  console.log('with the fake bridge connected')
  const bridgeA = startFakeBridge()
  const online = await waitFor('bridge to connect', async () => {
    const s = await status()
    return s.connected && s.models.length > 0 ? s : null
  })
  check('status reports connected in test mode', online.testMode === true && online.windows === 1)
  check('models are listed', online.models[0]?.id === 'fake-model')
  check('environment is passed through', online.environment.appName === 'fake-bridge')

  const plain = await prompt({ prompt: 'Say hello' })
  check('plain prompt streams chunks then done', types(plain.events).at(-1) === 'done' && text(plain.events).includes('Say hello'), JSON.stringify(plain.events))
  check('done carries model and duration', plain.events.at(-1).model?.includes('Fake') && plain.events.at(-1).durationMs >= 0)
  check('answer arrived in several chunks', plain.events.filter((e) => e.type === 'chunk').length > 3)

  const structured = await prompt({ prompt: 'Why is checkout failing?', structured: true })
  const parsed = structured.events.find((e) => e.type === 'parsed')
  check('structured prompt yields a parsed answer before done', !!parsed && typeof parsed.diagnosis === 'string' && parsed.confidence === 10 && types(structured.events).at(-1) === 'done', JSON.stringify(structured.events.slice(-3)))

  const tools = await prompt({ prompt: 'Why is checkout failing?', structured: true, offerTools: true })
  const call = tools.events.find((e) => e.type === 'tool_call')
  const result = tools.events.find((e) => e.type === 'tool_result')
  const toolParsed = tools.events.find((e) => e.type === 'parsed')
  check('model calls get_pod_logs with its input', call?.name === 'get_pod_logs' && call.input.namespace === 'demo', JSON.stringify(call))
  check('tool result comes from the mock toolbelt', result?.output.includes('no cluster was contacted') && result.output.includes('namespace=demo'))
  check('answer uses the tool output', toolParsed?.diagnosis.includes('Connection refused') && toolParsed.confidence === 72, JSON.stringify(toolParsed))
  check('done reports one tool round', tools.events.at(-1).toolRounds === 1)

  const wrongModel = await prompt({ prompt: 'hi', modelId: 'no-such-model' })
  check('unknown model ends with an error event', wrongModel.events.at(-1)?.type === 'error' && wrongModel.events.at(-1).code === 'model_not_found', JSON.stringify(wrongModel.events))

  const replay = await follow(plain.id)
  check('a finished run can be replayed', replay.length === plain.events.length)
  const unknown = await follow('does-not-exist')
  check('unknown prompt id yields one error event', unknown.length === 1 && unknown[0].code === 'unknown_prompt')

  console.log('several VS Code windows')
  const bridgeB = startFakeBridge()
  await waitFor('second window', async () => (await status()).windows === 2)
  check('two windows are counted', true)
  bridgeA.kill('SIGKILL')
  await waitFor('first window to drop', async () => (await status()).windows === 1)
  const afterDrop = await prompt({ prompt: 'still there?' })
  check('prompts move to the remaining window', types(afterDrop.events).at(-1) === 'done')
  bridgeB.kill('SIGKILL')
  await waitFor('bridge to go offline', async () => (await status()).connected === false)
  check('status returns to not connected', true)
} catch (error) {
  failures += 1
  console.error(` FAIL  ${error.message}`)
  for (const child of children) if (child.output) console.error(child.output.split('\n').slice(-25).join('\n'))
} finally {
  for (const child of children) child.kill('SIGKILL')
  rmSync(home, { recursive: true, force: true })
}

console.log(failures === 0 ? '\nAll end-to-end checks passed.' : `\n${failures} check(s) failed.`)
process.exit(failures === 0 ? 0 : 1)
