#!/usr/bin/env node
// End-to-end check of the bridge path without VS Code or a cluster:
//   UI (this script) → backend jar → /ws/bridge → fake bridge (real BridgeClient, fake model) → back,
//   with scripts/fake-oc.sh standing in for the OpenShift CLI.
// Needs: backend/target/triage-agent-*.jar and triage-bridge/dist/fake-bridge.js (run scripts/build.sh).
import { spawn } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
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
const ocLog = join(home, 'oc-invocations.log')
// where the fake bridge runs shell commands, and a file one of them is asked to delete
const workFolder = join(home, 'work')
mkdirSync(workFolder)
const marker = join(workFolder, 'triage-agent-fake-marker.tmp')
/** What the fake oc was asked to run on behalf of the model (not the app's own version and config lookups). */
const ocInvocations = () =>
  (existsSync(ocLog) ? readFileSync(ocLog, 'utf8').split('\n') : []).filter((line) => line && !/^(version|config) /.test(line))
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
    TRIAGE_FAKE_FOLDER: workFolder,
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

/** @param onApproval called with (prompt id, the approval_requested event, the events so far) */
async function prompt(body, onApproval) {
  const res = await fetch(`${base}/v1/prompts`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  })
  if (res.status !== 202) return { status: res.status, body: await res.json(), events: [] }
  const { id } = await res.json()
  return { status: 202, id, events: await follow(id, (event, events) => event.type === 'approval_requested' && onApproval?.(id, event, events)) }
}

function follow(id, onEvent) {
  return new Promise((resolve, reject) => {
    const events = []
    const ws = new WebSocket(`ws://127.0.0.1:${port}/ws/prompts/${id}`)
    ws.on('message', (data) => {
      const event = JSON.parse(data.toString())
      events.push(event)
      onEvent?.(event, [...events])
    })
    ws.on('close', () => resolve(events))
    ws.on('error', reject)
  })
}

const decide = (id, callId, approve, headers = {}) =>
  fetch(`${base}/v1/prompts/${id}/approvals/${callId}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...headers },
    body: JSON.stringify({ approve }),
  })
const of = (events, type) => events.filter((e) => e.type === type)

const getJson = async (path) => {
  const res = await fetch(`${base}${path}`)
  return { status: res.status, body: await res.json() }
}

const types = (events) => events.map((e) => e.type)
const text = (events) => events.filter((e) => e.type === 'chunk').map((e) => e.text).join('')

try {
  start(
    'java',
    ['-jar', join(jarDir, jar), `--server.port=${port}`, `--triage.home=${home}`, `--triage.oc.path=${join(root, 'scripts/fake-oc.sh')}`],
    { FAKE_OC_LOG: ocLog },
  )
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
  const nonce = require('node:crypto').randomBytes(32).toString('hex')
  const proofFor = (secret) => require('node:crypto').createHmac('sha256', secret).update(`triage-bridge client v2|${nonce}`).digest('hex')
  check('bridge socket with a proof of the token opens', (await handshake('/ws/bridge', { 'X-Triage-Nonce': nonce, 'X-Triage-Proof': proofFor(token) })) === 'open')
  check('bridge socket with a wrong proof is 401', (await handshake('/ws/bridge', { 'X-Triage-Nonce': nonce, 'X-Triage-Proof': proofFor('a-guess') })) === 401)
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

  console.log('toolsets and clusters')
  const toolsets = await getJson('/v1/toolsets')
  check('toolsets list oc first, then the sample tool', toolsets.body.map((t) => t.id).join() === 'oc,sample', JSON.stringify(toolsets.body))
  check('the oc toolset offers run_oc', toolsets.body[0].tools[0]?.name === 'run_oc')
  const quick = await getJson('/v1/clusters')
  check(
    'clusters come from the oc logins, unchecked at first',
    quick.body.ocAvailable === true && quick.body.ocVersion === '4.99.0-fake' && quick.body.currentContext === 'demo' &&
      quick.body.contexts.map((c) => `${c.name}:${c.login}`).join() === 'demo:unknown,old-lab:unknown',
    JSON.stringify(quick.body),
  )
  const checked = await getJson('/v1/clusters?check=true')
  check(
    'a login check tells a working login from an expired one',
    checked.body.contexts.map((c) => `${c.name}:${c.login}`).join() === 'demo:ok,old-lab:expired' && checked.body.contexts[0].user === 'developer',
    JSON.stringify(checked.body.contexts),
  )
  check('no token is ever in the cluster list', !JSON.stringify(checked.body).toLowerCase().includes('token'))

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

  const tools = await prompt({ prompt: 'Why is checkout failing?', structured: true, toolset: 'sample' })
  const call = tools.events.find((e) => e.type === 'tool_call')
  const result = tools.events.find((e) => e.type === 'tool_result')
  const toolParsed = tools.events.find((e) => e.type === 'parsed')
  check('model calls get_pod_logs with its input', call?.name === 'get_pod_logs' && call.input.namespace === 'demo', JSON.stringify(call))
  check('tool result comes from the mock toolbelt', result?.output.includes('no cluster was contacted') && result.output.includes('namespace=demo'))
  check('answer uses the tool output', toolParsed?.diagnosis.includes('Connection refused') && toolParsed.confidence === 72, JSON.stringify(toolParsed))
  check('done reports one tool round', tools.events.at(-1).toolRounds === 1)
  check('call and result share a call id', !!call?.callId && call.callId === result?.callId && result.outcome === 'ok')

  const unknownToolset = await prompt({ prompt: 'hi', toolset: 'no-such-toolset' })
  check('an unknown toolset is refused with 400', unknownToolset.status === 400, JSON.stringify(unknownToolset))

  console.log('read-only oc')
  const before = ocInvocations().length
  const oc = await prompt({ prompt: 'Why is checkout failing?', structured: true, toolset: 'oc' })
  const ocCalls = oc.events.filter((e) => e.type === 'tool_call')
  const ocResults = oc.events.filter((e) => e.type === 'tool_result')
  check('the model runs two oc commands', ocCalls.length === 2 && ocCalls[0].input.args.join(' ') === 'get pods -n demo', JSON.stringify(ocCalls))
  check('each result shows the command that really ran', ocResults[0]?.output.startsWith('$ oc get pods -n demo --request-timeout=20s\n'), ocResults[0]?.output.slice(0, 80))
  check('the pod list reaches the model', ocResults[0]?.output.includes('CrashLoopBackOff') && ocResults[0].outcome === 'ok')
  check('secret values in a log are masked', ocResults[1]?.output.includes('PRICING_API_KEY=') && !ocResults[1].output.includes('pk_live_51Hfakefakefake'), ocResults[1]?.output)
  const ocParsed = oc.events.find((e) => e.type === 'parsed')
  check('the answer is built from the real output', ocParsed?.diagnosis.includes('Connection refused') && oc.events.at(-1).toolRounds === 2, JSON.stringify(ocParsed))
  const ran = ocInvocations().slice(before)
  check('oc really ran, once per command', ran.length === 2 && ran[0].startsWith('get pods -n demo') && ran[1].startsWith('logs '), JSON.stringify(ran))

  const beforeBlocked = ocInvocations().length
  const blocked = await prompt({ prompt: 'Please restart the checkout pod.', toolset: 'oc' })
  const blockedResults = blocked.events.filter((e) => e.type === 'tool_result')
  const refusal = blockedResults.at(-1)
  check('a command that changes the cluster is blocked', blockedResults.length === 3 && refusal?.outcome === 'blocked' && refusal.output.startsWith('BLOCKED:'), JSON.stringify(refusal))
  check('the run still finishes after a refusal', types(blocked.events).at(-1) === 'done')
  const ranBlocked = ocInvocations().slice(beforeBlocked)
  check('the blocked command never reached oc', ranBlocked.length === 2 && !ranBlocked.some((line) => line.includes('delete')), JSON.stringify(ranBlocked))

  console.log("VS Code's tools, approvals and auto-run")
  const withVsCode = await waitFor('the vscode toolset', async () => {
    const sets = (await getJson('/v1/toolsets')).body
    return sets.some((t) => t.id === 'vscode') ? sets : null
  })
  const vscode = withVsCode.find((t) => t.id === 'vscode')
  check(
    'the window offers its command tool (asks first) and a read-only tool',
    vscode.approvals === true && vscode.choices.map((c) => `${c.name}:${c.source}:${c.approval}:${c.selected}`).join() === 'triage_run_command:bridge:ask:true,copilot_readFile:vscode:none:true',
    JSON.stringify(vscode.choices),
  )

  let seenBeforeApproval
  const approved = await prompt({ prompt: 'Look around.', toolset: 'vscode' }, (id, event, events) => {
    seenBeforeApproval = events
    return decide(id, event.callId, true)
  })
  const approvedResults = of(approved.events, 'tool_result')
  check('a read-only tool runs without asking', approvedResults[0]?.name === 'copilot_readFile' && approvedResults[0].outcome === 'ok' && of(approved.events, 'approval_requested').length === 1, JSON.stringify(approved.events))
  check('a command waits for approval, and nothing runs while it waits', of(approved.events, 'approval_requested')[0]?.level === 'ask' && !seenBeforeApproval.some((e) => e.type === 'tool_result' && e.name === 'triage_run_command'))
  check('once approved, the command really runs in the shell', approvedResults[1]?.output === '$ echo triage-bridge-ok\ntriage-bridge-ok' && approvedResults[1].outcome === 'ok', JSON.stringify(approvedResults[1]))
  check('the approval is recorded as yours', of(approved.events, 'approval_resolved')[0]?.by === 'you' && of(approved.events, 'approval_resolved')[0].approved === true)
  check('the model gets the output and finishes', types(approved.events).at(-1) === 'done' && text(approved.events).includes('triage-bridge-ok'))

  const denied = await prompt({ prompt: 'Look around.', toolset: 'vscode' }, (id, event) => decide(id, event.callId, false))
  const deniedResult = of(denied.events, 'tool_result').find((e) => e.name === 'triage_run_command')
  check('a denied command is not run and the model is told', deniedResult?.outcome === 'denied' && deniedResult.output.startsWith('DENIED') && !text(denied.events).includes('triage-bridge-ok'), JSON.stringify(deniedResult))
  check('the run still finishes after a denial', types(denied.events).at(-1) === 'done')

  const auto = await prompt({ prompt: 'Look around.', toolset: 'vscode', autoRun: true })
  check('auto-run approves an ordinary command without asking', of(auto.events, 'approval_requested').length === 0 && of(auto.events, 'approval_resolved')[0]?.by === 'auto_run' && text(auto.events).includes('triage-bridge-ok'), JSON.stringify(auto.events))

  writeFileSync(marker, 'keep me\n')
  const risky = await prompt({ prompt: 'Look around, then clean up the marker file.', toolset: 'vscode', autoRun: true }, (id, event) => decide(id, event.callId, false))
  const riskyAsk = of(risky.events, 'approval_requested')
  check('auto-run still asks before a command that deletes', riskyAsk.length === 1 && riskyAsk[0].level === 'always_ask' && riskyAsk[0].reason === 'It deletes files', JSON.stringify(riskyAsk))
  check('denied, the file is still there', existsSync(marker) && of(risky.events, 'tool_result').at(-1)?.outcome === 'denied')
  const riskyApproved = await prompt({ prompt: 'Look around, then clean up the marker file.', toolset: 'vscode', autoRun: true }, (id, event) => decide(id, event.callId, true))
  check('approved by the person, it runs', !existsSync(marker) && of(riskyApproved.events, 'tool_result').at(-1)?.outcome === 'ok', JSON.stringify(of(riskyApproved.events, 'tool_result').at(-1)))

  const lateAnswer = await decide(approved.id, 'call-2', true)
  check('an approval that is not waiting is 404', lateAnswer.status === 404, String(lateAnswer.status))
  const foreignAnswer = await decide(approved.id, 'call-2', true, { Origin: 'https://evil.example' })
  check('an approval from a foreign origin is 403', foreignAnswer.status === 403, String(foreignAnswer.status))

  const chosen = await prompt({ prompt: 'Read the file.', toolset: 'vscode', tools: ['copilot_readFile'] })
  check('only the chosen tools are offered', of(chosen.events, 'tool_call').length === 1 && of(chosen.events, 'tool_call')[0].name === 'copilot_readFile' && of(chosen.events, 'tool_result')[0].outcome === 'ok', JSON.stringify(chosen.events))
  const noneChosen = await prompt({ prompt: 'hi', toolset: 'vscode', tools: [] })
  check('an empty choice of tools is refused with 400', noneChosen.status === 400, JSON.stringify(noneChosen))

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
