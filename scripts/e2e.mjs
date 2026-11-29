#!/usr/bin/env node
// End-to-end check of the bridge path without VS Code or a cluster:
//   UI (this script) → backend jar → /ws/bridge → fake bridge (real BridgeClient, fake models) → back,
//   with scripts/fake-oc.sh standing in for the OpenShift CLI, and a git repository in a temporary
//   folder standing in for a git server.
// Both agents are driven: Copilot is a scripted model inside the fake bridge; Claude is the real
// Claude gateway running dist/fake-claude.js, which calls the app's tools over MCP as Claude Code does.
// Devin is driven too: scripts/fake-devin.mjs stands in for its API, and a session is started with
// the request the page builds from the prompt box.
// Needs: backend/target/triage-agent-*.jar and triage-bridge/dist/fake-*.js (run scripts/build.sh).
import { execFileSync, spawn } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const require = createRequire(join(root, 'triage-bridge/package.json'))
const WebSocket = require('ws')

const port = 18000 + Math.floor(Math.random() * 1000)
const base = `http://127.0.0.1:${port}`
const devinPort = port + 1000
const devinBase = `http://127.0.0.1:${devinPort}`
const home = mkdtempSync(join(tmpdir(), 'triage-e2e-'))
const tokenFile = join(home, 'bridge-token')
const ocLog = join(home, 'oc-invocations.log')
// where the fake bridge would run shell commands if the app did not name a folder
const workFolder = join(home, 'work')
mkdirSync(workFolder)
// the app's workspace: repositories are cloned here, and shell commands start here
const workspace = join(home, 'workspace')
// a file one command is asked to delete; it is only found if the command starts in the workspace
const marker = join(workspace, 'triage-agent-fake-marker.tmp')
// the "git server": a repository with one commit, cloned through a file:// URL
const remote = join(home, 'remotes', 'checkout')
mkdirSync(remote, { recursive: true })
const git = (cwd, ...args) => execFileSync('git', args, { cwd, stdio: 'pipe' }).toString()
git(remote, 'init', '-q', '-b', 'main')
writeFileSync(join(remote, 'README.md'), 'checkout service\n')
git(remote, 'add', '-A')
git(remote, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-q', '-m', 'Add the readme')
const remoteUrl = `file://${remote}`
// its deploy repository beside it on the "git server", as the firm names them: <code repository>-cd
const cdRemote = join(home, 'remotes', 'checkout-cd')
mkdirSync(join(cdRemote, 'k8s-cd/charts/templates'), { recursive: true })
mkdirSync(join(cdRemote, 'k8s-cd/releases/test/demo/demo'), { recursive: true })
writeFileSync(join(cdRemote, 'k8s-cd/charts/Chart.yaml'), 'apiVersion: v2\nname: app\nversion: 1.0.0\n')
writeFileSync(join(cdRemote, 'k8s-cd/charts/values.yaml'), 'replicas: 1\n')
writeFileSync(join(cdRemote, 'k8s-cd/charts/templates/deployment.yaml'), 'apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: {{ .Release.Name }}\n')
writeFileSync(join(cdRemote, 'k8s-cd/releases/test/demo/demo/values.yaml'), 'namespace: demo\nclusterURL: demo.example\n')
git(cdRemote, 'init', '-q', '-b', 'main')
git(cdRemote, 'add', '-A')
git(cdRemote, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-q', '-m', 'Add the chart')
/** What the fake oc was asked to run on behalf of the model (not the app's own version and config lookups). */
const ocInvocations = () =>
  (existsSync(ocLog) ? readFileSync(ocLog, 'utf8').split('\n') : []).filter((line) => line && !/^(version|config) /.test(line))
const jarDir = join(root, 'backend/target')
const jar = readdirSync(jarDir).find((f) => /^triage-agent-.*\.jar$/.test(f))
if (!jar) throw new Error('backend jar not found; run scripts/build.sh first')

// two real pictures, one pixel each, for what a person would drop into the prompt box
const PNG_DATA_URL = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=='
const JPEG_DATA_URL =
  'data:image/jpeg;base64,/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAAMCAgICAgMCAgIDAwMDBAYEBAQEBAgGBgUGCQgKCgkICQkKDA8MCgsOCwkJDRENDg8QEBEQCgwSExIQEw8QEBD/yQALCAABAAEBAREA/8wABgAQEAX/2gAIAQEAAD8A0s8g/9k='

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

/** @param claudeMode how the fake Claude Code misbehaves, see triage-bridge/src/fake/fakeClaude.ts */
const startFakeBridge = (claudeMode = '') =>
  start('node', [join(root, 'triage-bridge/dist/fake-bridge.js'), `ws://127.0.0.1:${port}/ws/bridge`], {
    TRIAGE_BRIDGE_TOKEN_FILE: tokenFile,
    TRIAGE_FAKE_FOLDER: workFolder,
    FAKE_CLAUDE_MODE: claudeMode,
  })
const agentIn = (bridgeStatus, id) => bridgeStatus.agents.find((agent) => agent.id === id)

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

/**
 * @param onApproval called with (prompt id, the approval_requested event, the events so far, the session id)
 * @param onQuestion called the same way with the question event, when the model asks the person something
 */
async function prompt(body, onApproval, onQuestion) {
  const res = await fetch(`${base}/v1/prompts`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  })
  if (res.status !== 202) return { status: res.status, body: await res.json(), events: [] }
  const { id, conversation } = await res.json()
  const events = await follow(id, (event, seen) => {
    if (event.type === 'approval_requested') return onApproval?.(id, event, seen, conversation)
    if (event.type === 'question') return onQuestion?.(id, event, seen, conversation)
  })
  return { status: 202, id, conversation, events }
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
const answer = (id, callId, said, headers = {}) =>
  fetch(`${base}/v1/prompts/${id}/answers/${callId}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...headers },
    body: JSON.stringify({ answer: said }),
  })
const of = (events, type) => events.filter((e) => e.type === type)

const getJson = async (path) => {
  const res = await fetch(`${base}${path}`)
  return { status: res.status, body: await res.json() }
}

const postJson = async (path, body, headers = {}) => {
  const res = await fetch(`${base}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...headers },
    body: JSON.stringify(body),
  })
  return { status: res.status, body: res.status === 403 ? null : await res.json() }
}

const types = (events) => events.map((e) => e.type)
const text = (events) => events.filter((e) => e.type === 'chunk').map((e) => e.text).join('')

/** Starts the app over the same home folder, so a second start finds what the first one left. */
async function startApp() {
  const app = start(
    'java',
    [
      '-jar',
      join(jarDir, jar),
      `--server.port=${port}`,
      `--triage.home=${home}`,
      `--triage.oc.path=${join(root, 'scripts/fake-oc.sh')}`,
      `--triage.workspace.dir=${workspace}`,
      `--triage.devin.base-url=${devinBase}`,
      '--triage.devin.org-id=org-demo',
      `--triage.devin.oauth.token-url=${devinBase}/oauth2/token`,
      '--triage.devin.oauth.client-id=demo',
      '--triage.devin.oauth.client-secret=demo',
      '--triage.devin.poll.first=300ms',
      '--triage.devin.poll.max=1s',
      // watches look when this script asks them to, so that what it counts does not move by itself
      '--triage.watch.poll-seconds=3600',
    ],
    { FAKE_OC_LOG: ocLog, FAKE_OC_STATE: join(home, 'oc-logins') },
  )
  await waitFor('backend to start', async () => (await fetch(`${base}/v1/bridge/status`)).ok, 60_000)
  return app
}

/** Ends the app the hard way, as a crash or a closed laptop would, and waits until it is gone. */
async function killApp(app) {
  app.kill('SIGKILL')
  await waitFor('the app to go away', async () => {
    try {
      await fetch(`${base}/v1/bridge/status`)
      return false
    } catch {
      return true
    }
  })
}

const sessionFile = (id) => join(home, 'sessions', `${id}.json`)
const onDisk = (id) => (existsSync(sessionFile(id)) ? JSON.parse(readFileSync(sessionFile(id), 'utf8')) : null)

try {
  // the stand-in for Devin's API keeps running while the app is stopped and started again
  start('node', [join(root, 'scripts/fake-devin.mjs')], {
    FAKE_DEVIN_PORT: String(devinPort),
    FAKE_DEVIN_DIR: join(home, 'fake-devin'),
    FAKE_DEVIN_STEP_MS: '300',
  })
  let app = await startApp()

  console.log('before the bridge connects')
  const offline = await status()
  check('status reports not connected', offline.connected === false && offline.pairingTokenFile === tokenFile)
  check(
    'both agents are listed already, each saying what it needs',
    offline.agents.map((agent) => `${agent.id}:${agent.available}`).join() === 'copilot:false,claude:false' &&
      offline.agents.every((agent) => agent.problem.includes('not connected')),
    JSON.stringify(offline.agents),
  )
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
  check('toolsets list everything first, then each group', toolsets.body.map((t) => t.id).join() === 'all,session,oc,repos,files,sample', JSON.stringify(toolsets.body))
  check('the oc toolset offers run_oc', toolsets.body.find((t) => t.id === 'oc').tools[0]?.name === 'run_oc')
  check(
    "without VS Code, everything is the app's own tools, and the sample tool is not among them",
    toolsets.body[0].choices.map((c) => `${c.name}:${c.source}:${c.approval}:${c.selected}`).join() ===
      'update_plan:app:none:true,ask_user:app:none:true,report_findings:app:none:true,run_oc:app:none:true,list_repos:app:none:true,use_repo:app:none:true,read_file:app:none:true,edit_file:app:none:true,write_file:app:none:true',
    JSON.stringify(toolsets.body[0].choices),
  )
  const emptyWorkspace = await getJson('/v1/workspace')
  check(
    'the workspace folder is created and starts empty',
    emptyWorkspace.body.directory === workspace && existsSync(workspace) && emptyWorkspace.body.gitAvailable === true &&
      emptyWorkspace.body.repos.length === 0 && emptyWorkspace.body.gitBase === 'https://github.com',
    JSON.stringify(emptyWorkspace.body),
  )
  const quick = await getJson('/v1/clusters')
  check(
    'clusters come from the oc logins, unchecked at first',
    quick.body.ocAvailable === true && quick.body.ocVersion === '4.99.0-fake' && quick.body.currentContext === 'demo' &&
      quick.body.contexts.map((c) => `${c.name}:${c.login}`).join() === 'demo:unknown,demo-payments:unknown,old-lab:unknown',
    JSON.stringify(quick.body),
  )
  const checked = await getJson('/v1/clusters?check=true')
  check(
    'a login check tells a working login from an expired one',
    checked.body.contexts.map((c) => `${c.name}:${c.login}`).join() === 'demo:ok,demo-payments:ok,old-lab:expired' && checked.body.contexts[0].user === 'developer',
    JSON.stringify(checked.body.contexts),
  )
  check('no token is ever in the cluster list', !JSON.stringify(checked.body).toLowerCase().includes('token'))
  check(
    'the logins are also grouped by cluster: one entry for the two projects on demo',
    checked.body.clusters.map((c) => `${c.name}:${c.login}:${c.contexts}`).join() === 'demo.example:ok:2,old-lab.example:expired:1' &&
      checked.body.clusters[0].current === true && checked.body.clusters[0].namespaces.join() === 'demo,payments',
    JSON.stringify(checked.body.clusters),
  )

  console.log('signing in to a cluster')
  const ocBeforeLogin = ocInvocations().length
  const signIn = await postJson('/v1/clusters/login', { server: 'https://api.old-lab.example:6443' })
  check('signing in runs oc login in the browser way and reports what oc said', signIn.status === 200 && signIn.body.ok === true && signIn.body.message.includes('Logged into'), JSON.stringify(signIn))
  check('oc was asked to open the browser, with no token and no password', ocInvocations().slice(ocBeforeLogin).join() === 'login --web --server=https://api.old-lab.example:6443', JSON.stringify(ocInvocations().slice(ocBeforeLogin)))
  const afterSignIn = await getJson('/v1/clusters?check=true')
  check('the login that had expired works again', afterSignIn.body.clusters.map((c) => `${c.name}:${c.login}`).join() === 'demo.example:ok,old-lab.example:ok', JSON.stringify(afterSignIn.body.clusters))
  const pasted = await postJson('/v1/clusters/login', { command: 'oc login --token=sha256~fake-token-for-tests --server=https://api.new.example:6443' })
  check('a pasted login command adds a cluster, and its token is not repeated', pasted.status === 200 && pasted.body.ok === true && !JSON.stringify(pasted.body).includes('fake-token'), JSON.stringify(pasted))
  const withNew = await getJson('/v1/clusters')
  check('the new cluster is listed', withNew.body.clusters.some((c) => c.name === 'new.example'), JSON.stringify(withNew.body.clusters))
  const withPassword = await postJson('/v1/clusters/login', { command: 'oc login -u admin -p hunter2 https://api.new.example:6443' })
  check('a command with a password is refused with 400 and never run', withPassword.status === 400 && withPassword.body.error.includes('Passwords are not accepted') && !ocInvocations().some((line) => line.includes('hunter2')), JSON.stringify(withPassword))
  const refusedLogin = await postJson('/v1/clusters/login', { server: 'https://api.refused.example:6443' })
  check('a sign-in that fails says so in words', refusedLogin.status === 200 && refusedLogin.body.ok === false && refusedLogin.body.message.length > 0, JSON.stringify(refusedLogin))
  const foreignLogin = await postJson('/v1/clusters/login', { server: 'https://api.old-lab.example:6443' }, { Origin: 'https://evil.example' })
  check('a sign-in asked for by a foreign origin is 403', foreignLogin.status === 403, String(foreignLogin.status))

  console.log('with the fake bridge connected')
  const bridgeA = startFakeBridge()
  const online = await waitFor('bridge to connect', async () => {
    const s = await status()
    return s.connected && s.agents.every((agent) => agent.available) ? s : null
  })
  check('status reports connected in test mode', online.testMode === true && online.windows === 1)
  check("Copilot's models are listed", agentIn(online, 'copilot').models[0]?.id === 'fake-model', JSON.stringify(online.agents))
  check('environment is passed through', online.environment.appName === 'fake-bridge')

  const plain = await prompt({ prompt: 'Say hello' })
  check('plain prompt streams chunks then done', types(plain.events).at(-1) === 'done' && text(plain.events).includes('Say hello'), JSON.stringify(plain.events))
  check('done carries model and duration', plain.events.at(-1).model?.includes('Fake') && plain.events.at(-1).durationMs >= 0)
  check('with no agent named, Copilot answers', text(plain.events).startsWith('This is the fake bridge answering'), text(plain.events))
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
    "the window offers its command tool (asks first) and a read-only tool, and not Copilot's own editor, which only works in VS Code's chat view",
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

  // the fake bridge's own folder is elsewhere: the file is only found because commands start in the workspace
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

  console.log('every tool at once')
  const everything = (await getJson('/v1/toolsets')).body[0]
  check(
    "with VS Code connected, everything adds the command tool and VS Code's tools after the app's own",
    everything.id === 'all' && everything.approvals === true &&
      everything.choices.map((c) => `${c.name}:${c.source}:${c.approval}`).join() ===
        'update_plan:app:none,ask_user:app:none,report_findings:app:none,run_oc:app:none,list_repos:app:none,use_repo:app:none,read_file:app:none,edit_file:app:none,write_file:app:none,triage_run_command:bridge:ask,copilot_readFile:vscode:none',
    JSON.stringify(everything.choices),
  )
  const hello = await prompt({ prompt: 'Say hello', toolset: 'all' })
  check('a question that needs no tool uses none', of(hello.events, 'tool_call').length === 0 && types(hello.events).at(-1) === 'done', JSON.stringify(hello.events))
  check("the model is told what the person asked, apart from the app's guidance", text(hello.events).includes('answering "Say hello"'), text(hello.events))

  const beforeAll = ocInvocations().length
  const pods = await prompt({ prompt: 'Why are the pods in my OpenShift project failing?', structured: true, toolset: 'all' })
  check(
    'asked about pods, the model picks run_oc by itself, and nothing waits for approval',
    of(pods.events, 'tool_call').map((e) => e.name).join() === 'run_oc,run_oc' && of(pods.events, 'approval_requested').length === 0 &&
      ocInvocations().length === beforeAll + 2,
    JSON.stringify(of(pods.events, 'tool_call')),
  )
  check('and answers from what oc returned', pods.events.find((e) => e.type === 'parsed')?.diagnosis.includes('Connection refused'))

  console.log('the repository workspace')
  let cloneAsk
  const cloned = await prompt({ prompt: `Look at the repository: clone ${remoteUrl} and show its last commit.`, toolset: 'all' }, (id, event) => {
    cloneAsk = event
    return decide(id, event.callId, true)
  })
  const clonedCalls = of(cloned.events, 'tool_call')
  const clonedResults = of(cloned.events, 'tool_result')
  check('the model lists the workspace, asks for the repository, then looks inside it', clonedCalls.map((e) => e.name).join() === 'list_repos,use_repo,triage_run_command', JSON.stringify(clonedCalls))
  check('the workspace was empty', clonedResults[0]?.output.includes('There are no repositories in it yet') && clonedResults[0].outcome === 'ok', clonedResults[0]?.output)
  check(
    'a repository that is not there is cloned into the workspace',
    clonedResults[1]?.outcome === 'ok' && clonedResults[1].output.startsWith('Repository checkout was cloned.') &&
      clonedResults[1].output.includes(`Folder: ${join(workspace, 'checkout')}`) && existsSync(join(workspace, 'checkout', '.git')) &&
      readFileSync(join(workspace, 'checkout', 'README.md'), 'utf8') === 'checkout service\n',
    clonedResults[1]?.output,
  )
  check('cloning from a folder on this Mac does not ask; the shell command does', of(cloned.events, 'approval_requested').length === 1 && cloneAsk?.level === 'ask' && cloneAsk.callId === clonedCalls[2]?.callId, JSON.stringify(cloneAsk))
  check(
    "a command given the repository's folder name runs inside the clone",
    clonedCalls[2]?.input.cwd === 'checkout' && clonedResults[2]?.outcome === 'ok' && /^\$ git log --oneline -1\n[0-9a-f]{7,} Add the readme$/.test(clonedResults[2].output),
    JSON.stringify(clonedResults[2]),
  )
  check('nothing is left behind by the clone', readdirSync(workspace).filter((name) => name.startsWith('.')).length === 0, readdirSync(workspace).join())

  writeFileSync(join(workspace, 'checkout', 'notes.txt'), 'my own notes\n')
  const reused = await prompt({ prompt: 'Look at the repository: use checkout and show its last commit.', toolset: 'all', autoRun: true })
  const reusedResults = of(reused.events, 'tool_result')
  check('the second time, the repository is found, not cloned again', reusedResults[0]?.output.includes('1 repository:') && reusedResults[1]?.output.startsWith('Repository checkout is ready.') && reusedResults[1].output.includes('Already in the workspace'), reusedResults[1]?.output)
  check('what was in the folder is still there', readFileSync(join(workspace, 'checkout', 'notes.txt'), 'utf8') === 'my own notes\n' && reusedResults[1]?.output.includes('1 uncommitted change'))
  check('auto-run approves the shell command', of(reused.events, 'approval_requested').length === 0 && of(reused.events, 'approval_resolved')[0]?.by === 'auto_run' && reusedResults[2]?.output.includes('Add the readme'), JSON.stringify(reused.events))

  const stranger = await prompt({ prompt: 'Look at the repository: clone https://git.stranger.example/acme/pricing.git please.', toolset: 'all', autoRun: true }, (id, event) => decide(id, event.callId, false))
  const strangerAsk = of(stranger.events, 'approval_requested')
  check(
    'auto-run still asks before cloning from a server the workspace has never used',
    strangerAsk.length === 1 && strangerAsk[0].level === 'always_ask' && strangerAsk[0].reason === 'It clones from git.stranger.example, which this workspace has not used before',
    JSON.stringify(strangerAsk),
  )
  check('denied, nothing is cloned', of(stranger.events, 'tool_result').find((e) => e.name === 'use_repo')?.outcome === 'denied' && !existsSync(join(workspace, 'pricing')))

  const listed = await getJson('/v1/workspace')
  check(
    'the page can list the workspace',
    listed.body.repos.length === 1 && listed.body.repos[0].name === 'checkout' && listed.body.repos[0].branch === 'main' &&
      listed.body.repos[0].subject === 'Add the readme' && listed.body.repos[0].changedFiles === 1,
    JSON.stringify(listed.body.repos),
  )
  writeFileSync(join(remote, 'CHANGELOG.md'), 'second\n')
  git(remote, 'add', '-A')
  git(remote, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-q', '-m', 'Add a changelog')
  const updated = await postJson('/v1/workspace/repos', { repo: 'checkout', update: true })
  check(
    'the page can update a repository: a fast-forward that keeps local files',
    updated.status === 200 && updated.body.cloned === false && updated.body.ok === true && updated.body.repo.subject === 'Add a changelog' &&
      updated.body.notes.includes('Fast-forwarded 1 commit to origin/main.') && existsSync(join(workspace, 'checkout', 'notes.txt')),
    JSON.stringify(updated.body),
  )
  const badReference = await postJson('/v1/workspace/repos', { repo: '--upload-pack=evil' })
  check('something that is not a repository is refused with 400', badReference.status === 400, JSON.stringify(badReference))
  const missing = await postJson('/v1/workspace/repos', { repo: `file://${join(home, 'remotes', 'nope')}` })
  check('a clone git cannot do is 422 with what git said, and leaves nothing behind', missing.status === 422 && /nope/.test(missing.body.error) && !existsSync(join(workspace, 'nope')), JSON.stringify(missing))
  const foreignClone = await postJson('/v1/workspace/repos', { repo: remoteUrl }, { Origin: 'https://evil.example' })
  check('a clone asked for by a foreign origin is 403', foreignClone.status === 403, String(foreignClone.status))

  const branches = await getJson('/v1/workspace/repos/checkout/branches')
  check("the page can list a repository's branches", branches.status === 200 && branches.body.repo === 'checkout' && branches.body.current === 'main' && branches.body.branches.join() === 'main', JSON.stringify(branches))
  git(remote, 'branch', 'hotfix/probe')
  const refreshed = await getJson('/v1/workspace/repos/checkout/branches?refresh=true')
  check('and sees a branch pushed since, once it looks again', refreshed.body.branches.includes('hotfix/probe') && refreshed.body.total === 2, JSON.stringify(refreshed.body))
  const noSuchRepo = await getJson('/v1/workspace/repos/nope/branches')
  check('branches of a repository that is not there are 404', noSuchRepo.status === 404, JSON.stringify(noSuchRepo))
  const switched = await postJson('/v1/workspace/repos', { repo: 'checkout', branch: 'hotfix/probe', update: true })
  check('choosing a branch switches to it and pulls', switched.status === 200 && switched.body.ok === true && switched.body.repo.branch === 'hotfix/probe', JSON.stringify(switched.body))
  await postJson('/v1/workspace/repos', { repo: 'checkout', branch: 'main', update: true })

  console.log('a session that carries on')
  const opening = await prompt({ prompt: 'Say hello', toolset: 'all' })
  check('a prompt starts a session and says which', /^[0-9a-f-]{36}$/.test(opening.conversation ?? '') && opening.conversation !== opening.id, JSON.stringify(opening.conversation))
  const recall = await prompt({ prompt: 'What did I ask you before this?', toolset: 'all', conversation: opening.conversation })
  check('a follow-up in it is answered by a model that was given what was said', recall.conversation === opening.conversation && text(recall.events).includes('Before this you asked: "Say hello"'), text(recall.events))
  const recallAgain = await prompt({ prompt: 'And what did I ask in all?', toolset: 'all', conversation: opening.conversation })
  check('and the next one sees both', text(recallAgain.events).includes('"Say hello", then "What did I ask you before this?"'), text(recallAgain.events))
  const fresh = await prompt({ prompt: 'What did I ask you before this?', toolset: 'all' })
  check('another session knows nothing of it', fresh.conversation !== opening.conversation && text(fresh.events).includes('the first thing you asked'), text(fresh.events))
  const gone = await prompt({ prompt: 'hello again', conversation: 'no-such-session' })
  check('a session the app no longer has is 404 and says so', gone.status === 404 && gone.body.error.includes('no longer kept'), JSON.stringify(gone))
  let whileBusy
  await prompt({ prompt: 'Look around.', toolset: 'vscode', conversation: opening.conversation }, async (id, event, _seen, conversation) => {
    whileBusy = await prompt({ prompt: 'hurry up', conversation })
    return decide(id, event.callId, false)
  })
  check('a session answers one message at a time: a second one meanwhile is 409', whileBusy?.status === 409 && whileBusy.body.error.includes('still answering'), JSON.stringify(whileBusy))
  const afterBusy = await prompt({ prompt: 'What did I ask in all?', toolset: 'all', conversation: opening.conversation })
  check('and it carries on afterwards, tool calls and all', types(afterBusy.events).at(-1) === 'done' && text(afterBusy.events).includes('then "Look around."'), text(afterBusy.events))

  console.log('what is picked in the prompt box')
  const skills = await getJson('/v1/skills')
  check(
    'the app ships with three skills and says where your own go',
    skills.status === 200 && skills.body.skills.map((skill) => `${skill.id}:${skill.source}`).join() === 'reproduce-issue:built-in,triage-openshift-issue:built-in,what-changed:built-in' &&
      skills.body.skills.every((skill) => skill.name && skill.description && skill.body.includes('report_findings')) && skills.body.folder === join(home, 'skills'),
    JSON.stringify(skills.body).slice(0, 400),
  )
  mkdirSync(join(home, 'skills'))
  writeFileSync(join(home, 'skills', 'check-certificates.md'), '---\nname: Check certificates\ndescription: See which certificates expire soon\n---\n1. List the routes.\n2. Read each certificate.\n')
  writeFileSync(join(home, 'skills', 'what-changed.md'), '# What changed, our way\n\nAsk the release channel first.\n')
  mkdirSync(join(workspace, 'checkout', 'skills'))
  writeFileSync(join(workspace, 'checkout', 'skills', 'warm-the-cache.md'), '1. Call the warm-up endpoint.\n')
  const withOwn = await getJson('/v1/skills')
  check(
    'a skill file written a moment ago is listed, yours replaces a built-in one of the same name, and a repository brings its own',
    withOwn.body.skills.map((skill) => `${skill.id}:${skill.source}`).join() ===
      'reproduce-issue:built-in,triage-openshift-issue:built-in,what-changed:yours,checkout/warm-the-cache:checkout,check-certificates:yours' &&
      withOwn.body.skills.find((skill) => skill.id === 'what-changed').name === 'What changed, our way',
    JSON.stringify(withOwn.body.skills.map((skill) => [skill.id, skill.source, skill.name])),
  )
  const picking = await prompt({ prompt: 'What was picked?', toolset: 'all', repos: ['checkout'], clusters: ['demo-payments'], skills: ['triage-openshift-issue', 'check-certificates'] })
  check(
    'the model is told the repositories, clusters and skills that were picked',
    text(picking.events) === 'This is the fake bridge. Repositories: checkout on main. Clusters: demo-payments. Skills: Triage an OpenShift issue, Check certificates.',
    text(picking.events),
  )
  const stillPicked = await prompt({ prompt: 'And now, what is picked?', toolset: 'all', conversation: picking.conversation })
  check(
    'the session keeps its repositories and clusters; a skill goes with one message only',
    text(stillPicked.events) === 'This is the fake bridge. Repositories: checkout on main. Clusters: demo-payments. Skills: none.',
    text(stillPicked.events),
  )
  const pickedForClaude = await prompt({ prompt: 'What is picked here?', toolset: 'all', agent: 'claude', conversation: picking.conversation, skills: ['checkout/warm-the-cache'] })
  check(
    'another agent taking the session over is told the same, and takes a skill from a repository',
    text(pickedForClaude.events).includes('Repositories: checkout on main. Clusters: demo-payments. Skills: Warm the cache.'),
    text(pickedForClaude.events),
  )
  const nothingPicked = await prompt({ prompt: 'What was picked?', toolset: 'all' })
  check('a session with nothing picked is told nothing', text(nothingPicked.events).endsWith('Repositories: none. Clusters: none. Skills: none.'), text(nothingPicked.events))
  const noSuchPick = await prompt({ prompt: 'hello', repos: ['billing'] })
  check('a repository that is not in the workspace is 400 and says so', noSuchPick.status === 400 && noSuchPick.body.error.includes('billing is not in the workspace'), JSON.stringify(noSuchPick))
  const noSuchCluster = await prompt({ prompt: 'hello', clusters: ['south'] })
  check('a cluster login that is not there is 400 and says so', noSuchCluster.status === 400 && noSuchCluster.body.error.includes('no cluster login named south'), JSON.stringify(noSuchCluster))
  const noSuchSkill = await prompt({ prompt: 'hello', skills: ['fly-to-the-moon'] })
  check('a skill that is not there is 400 and says so', noSuchSkill.status === 400 && noSuchSkill.body.error.includes('no skill named fly-to-the-moon'), JSON.stringify(noSuchSkill))
  rmSync(join(workspace, 'checkout', 'skills'), { recursive: true })

  console.log('a model that stops in the middle')
  const beforeInvestigation = ocInvocations().length
  const investigation = await prompt({ prompt: 'Investigate why checkout is failing.', toolset: 'all' })
  const investigationTypes = types(investigation.events).filter((type) => type !== 'chunk')
  check(
    'a model that looks once and stops is told to carry on, and then reports',
    investigationTypes.join() === 'tool_call,plan,tool_result,tool_call,tool_result,nudged,tool_call,tool_result,tool_call,plan,tool_result,tool_call,findings,tool_result,done',
    investigationTypes.join(),
  )
  const plans = of(investigation.events, 'plan').map((event) => event.plan.steps.map((step) => `${step.text}:${step.status}`).join())
  check(
    'the model shows its plan first, and every step is ticked off before the report',
    plans.length === 2 && plans[0] === "List the pods:in_progress,Read the failing pod's log:pending,Report the cause:pending" &&
      plans[1] === "List the pods:done,Read the failing pod's log:done,Report the cause:done",
    JSON.stringify(plans),
  )
  check(
    'the plan tool answers at once and tells the model to carry on',
    of(investigation.events, 'tool_result').filter((event) => event.name === 'update_plan').every((event) => event.outcome === 'ok' && event.output.includes('Carry on')),
  )
  check('the person is told why it went on', of(investigation.events, 'nudged')[0]?.reason === 'stopped_early')
  const report = of(investigation.events, 'findings')[0]?.findings
  check(
    'the report names the cause, the file and line, the evidence, a fix and a confidence',
    report?.rootCause.includes('pricing-service:8080') && report.locations[0].file === 'checkout/src/main/resources/application.yml' && report.locations[0].line === 14 &&
      report.evidence.length === 2 && report.fix.includes('pricing.url') && report.confidence === 82 && report.notChecked.length === 1,
    JSON.stringify(report),
  )
  check('both halves really looked at the cluster', ocInvocations().slice(beforeInvestigation).map((line) => line.split(' ')[0]).join() === 'get,logs', JSON.stringify(ocInvocations().slice(beforeInvestigation)))
  check('it is one answer: one done, counting the tool rounds of both halves', of(investigation.events, 'done').length === 1 && investigation.events.at(-1).toolRounds === 3, JSON.stringify(investigation.events.at(-1)))
  check('what the model said before and after is all there', text(investigation.events).includes('I will look at its log next.') && text(investigation.events).includes('The report has the cause'), text(investigation.events))
  const afterReport = await prompt({ prompt: 'What did I ask you before this?', toolset: 'all', conversation: investigation.conversation })
  check("the app's own push is not something the person asked", text(afterReport.events).includes('Before this you asked: "Investigate why checkout is failing."'), text(afterReport.events))

  console.log('a report about a cluster alone')
  const clusterOnly = await prompt({ prompt: 'Why is the checkout pod out of memory?', toolset: 'all' })
  const bare = of(clusterOnly.events, 'findings')[0]?.findings
  check(
    'a report with no file to point at, no evidence and nothing left unchecked still carries its lists, empty: the page reads them',
    Array.isArray(bare?.locations) && bare.locations.length === 0 && Array.isArray(bare.evidence) && bare.evidence.length === 0 &&
      Array.isArray(bare.notChecked) && bare.notChecked.length === 0 && bare.confidence === 90,
    JSON.stringify(bare),
  )
  check('and the run ends as usual', types(clusterOnly.events).at(-1) === 'done', types(clusterOnly.events).join())
  const bareKept = (await getJson(`/v1/sessions/${clusterOnly.conversation}`)).body.turns[0].events.find((event) => event.type === 'findings')?.findings
  check('opened again from the sidebar, the report has its lists too', Array.isArray(bareKept?.locations) && Array.isArray(bareKept.evidence) && Array.isArray(bareKept.notChecked), JSON.stringify(bareKept))

  console.log('files in the workspace')
  const notes = join(workspace, 'triage-agent-fake', 'notes.md')
  const editAsks = []
  const edited = await prompt({ prompt: 'Edit a file for me.', toolset: 'all' }, (id, event) => {
    editAsks.push(event)
    return decide(id, event.callId, true)
  })
  const editCalls = of(edited.events, 'tool_call').map((event) => event.name)
  check("Copilot's own editor is not offered, so the model goes straight to the app's file tools", editCalls.join() === 'write_file,edit_file,read_file', editCalls.join())
  check(
    'writing and editing wait for approval, reading does not',
    editAsks.length === 2 && editAsks.every((ask) => ask.level === 'ask' && ask.reason === 'It changes a file in your workspace folder'),
    JSON.stringify(editAsks),
  )
  check('the file is in the workspace folder, with the change', readFileSync(notes, 'utf8') === '# Notes\n\nfirst line\nsecond line, changed\n')
  const editResult = of(edited.events, 'tool_result').find((event) => event.name === 'edit_file')
  check(
    'the edit says which line it changed, with what was taken out and what was put in',
    editResult?.outcome === 'ok' && editResult.output === 'Edited triage-agent-fake/notes.md: 1 place changed\n@@ line 4\n- second line\n+ second line, changed',
    editResult?.output,
  )
  check(
    'the model reads the file back with its line numbers',
    text(edited.events).includes('triage-agent-fake/notes.md, lines 1-4 of 4') && text(edited.events).includes('     4\tsecond line, changed'),
    text(edited.events),
  )
  rmSync(join(workspace, 'triage-agent-fake'), { recursive: true })
  const autoEdited = await prompt({ prompt: 'Edit a file for me, and one outside.', toolset: 'all', autoRun: true })
  check(
    'auto-run approves changes to files in the workspace without asking',
    of(autoEdited.events, 'approval_requested').length === 0 && of(autoEdited.events, 'approval_resolved').filter((event) => event.by === 'auto_run').length === 2,
    JSON.stringify(of(autoEdited.events, 'approval_resolved')),
  )
  const outsideResult = of(autoEdited.events, 'tool_result').at(-1)
  check(
    'a file outside the workspace folder is refused without asking, and nothing is written',
    outsideResult?.name === 'write_file' && outsideResult.outcome === 'failed' && outsideResult.output.includes('only works on files inside the workspace folder') &&
      !existsSync(join(home, 'outside-the-workspace.txt')),
    JSON.stringify(outsideResult),
  )
  rmSync(join(workspace, 'triage-agent-fake'), { recursive: true })

  console.log('a question for the person')
  let question
  let seenBeforeAnswer
  const asked = await prompt({ prompt: 'Ask me which environment this is.', toolset: 'all' }, undefined, (id, event, seen) => {
    question = event
    seenBeforeAnswer = seen
    return answer(id, event.callId, '  prod ')
  })
  check('the model can ask, with answers to pick from and why it asks', question?.question === 'Which environment is this in?' && question.options.join() === 'dev,prod' && question.why.includes('different clusters'), JSON.stringify(question))
  check('it waits for the answer', !seenBeforeAnswer.some((e) => e.type === 'tool_result'))
  check('the answer is recorded as yours and goes back to the model', of(asked.events, 'answered')[0]?.answer === 'prod' && of(asked.events, 'answered')[0].by === 'you' && text(asked.events).includes('Your answer reached me as: The user answered: prod'), JSON.stringify(asked.events))
  check('a short answer after a tool is checked with the model, and its "DONE" is never shown', !types(asked.events).includes('nudged') && !text(asked.events).includes('DONE') && of(asked.events, 'done').length === 1, text(asked.events))
  const lateSaid = await answer(asked.id, question.callId, 'dev')
  check('an answer to a question that is not waiting is 404', lateSaid.status === 404, String(lateSaid.status))
  const foreignSaid = await answer(asked.id, question.callId, 'dev', { Origin: 'https://evil.example' })
  check('an answer from a foreign origin is 403', foreignSaid.status === 403, String(foreignSaid.status))

  console.log('Claude, through the same bridge')
  const claudeAgent = agentIn(online, 'claude')
  check(
    'Claude is listed next to Copilot, with its own models and where Claude Code was found',
    online.agents.map((agent) => agent.id).join() === 'copilot,claude' && claudeAgent.label === 'Claude' &&
      claudeAgent.models.map((model) => model.id).join() === 'opus,sonnet,haiku' && claudeAgent.details.source === 'test' &&
      claudeAgent.details.version === '9.9.9-fake' && claudeAgent.details.signedIn === true,
    JSON.stringify(claudeAgent),
  )
  const claudePlain = await prompt({ agent: 'claude', prompt: 'Say hello', modelId: 'opus' })
  const claudeDone = claudePlain.events.at(-1)
  check('a prompt for Claude is answered by Claude Code', claudeDone?.type === 'done' && text(claudePlain.events).startsWith('This is the fake Claude Code answering "Say hello"'), JSON.stringify(claudePlain.events))
  check('done names Claude Code, the model and the conversation', claudeDone.model === 'Claude Code · fake-claude-opus' && /^[0-9a-f-]{36}$/.test(claudeDone.session ?? '') && claudeDone.durationMs >= 0, JSON.stringify(claudeDone))
  check("Copilot's answers carry no conversation id", plain.events.at(-1).session == null)

  const beforeClaudeOc = ocInvocations().length
  const claudeOc = await prompt({ agent: 'claude', prompt: 'Why is checkout failing?', structured: true, toolset: 'oc' })
  const claudeOcResults = of(claudeOc.events, 'tool_result')
  check(
    "Claude calls the app's oc tool by its own name, and oc really runs",
    of(claudeOc.events, 'tool_call').map((e) => `${e.name} ${e.input.args[0]}`).join() === 'run_oc get,run_oc logs' &&
      ocInvocations().length === beforeClaudeOc + 2 && claudeOcResults[0]?.output.startsWith('$ oc get pods -n demo --request-timeout=20s\n'),
    JSON.stringify(of(claudeOc.events, 'tool_call')),
  )
  check('the output is masked for Claude as for Copilot', claudeOcResults[1]?.output.includes('PRICING_API_KEY=') && !claudeOcResults[1].output.includes('pk_live_51Hfakefakefake'))
  check('the structured answer is parsed the same way', claudeOc.events.find((e) => e.type === 'parsed')?.diagnosis.includes('Connection refused') && claudeOc.events.at(-1).toolRounds === 2, JSON.stringify(claudeOc.events.slice(-2)))

  const claudeBlocked = await prompt({ agent: 'claude', prompt: 'Please restart the checkout pod.', toolset: 'oc' })
  check('a command that changes the cluster is blocked for Claude too', of(claudeBlocked.events, 'tool_result').at(-1)?.outcome === 'blocked' && types(claudeBlocked.events).at(-1) === 'done', JSON.stringify(of(claudeBlocked.events, 'tool_result').at(-1)))

  let claudeSeenBeforeApproval
  const claudeApproved = await prompt({ agent: 'claude', prompt: 'Look around.', toolset: 'vscode' }, (id, event, events) => {
    claudeSeenBeforeApproval = events
    return decide(id, event.callId, true)
  })
  const claudeApprovedResults = of(claudeApproved.events, 'tool_result')
  check("Claude's read-only call runs without asking", claudeApprovedResults[0]?.name === 'copilot_readFile' && claudeApprovedResults[0].outcome === 'ok' && of(claudeApproved.events, 'approval_requested').length === 1, JSON.stringify(claudeApproved.events))
  check("Claude's command waits for approval, and nothing runs while it waits", of(claudeApproved.events, 'approval_requested')[0]?.level === 'ask' && !claudeSeenBeforeApproval.some((e) => e.type === 'tool_result' && e.name === 'triage_run_command'))
  check('once approved, it runs in the shell and Claude gets the output', claudeApprovedResults[1]?.output === '$ echo triage-bridge-ok\ntriage-bridge-ok' && types(claudeApproved.events).at(-1) === 'done' && text(claudeApproved.events).includes('triage-bridge-ok'), JSON.stringify(claudeApprovedResults[1]))

  const claudeDenied = await prompt({ agent: 'claude', prompt: 'Look around.', toolset: 'vscode' }, (id, event) => decide(id, event.callId, false))
  const claudeDeniedResult = of(claudeDenied.events, 'tool_result').find((e) => e.name === 'triage_run_command')
  check('a command denied to Claude is not run, and Claude is told', claudeDeniedResult?.outcome === 'denied' && claudeDeniedResult.output.startsWith('DENIED') && types(claudeDenied.events).at(-1) === 'done', JSON.stringify(claudeDeniedResult))

  writeFileSync(marker, 'keep me\n')
  const claudeRisky = await prompt({ agent: 'claude', prompt: 'Look around, then clean up the marker file.', toolset: 'vscode', autoRun: true }, (id, event) => decide(id, event.callId, false))
  check(
    'auto-run covers an ordinary command from Claude and still asks before one that deletes',
    of(claudeRisky.events, 'approval_resolved').some((e) => e.by === 'auto_run') && of(claudeRisky.events, 'approval_requested').length === 1 &&
      of(claudeRisky.events, 'approval_requested')[0].level === 'always_ask' && existsSync(marker),
    JSON.stringify(claudeRisky.events),
  )
  rmSync(marker)

  const claudeHello = await prompt({ agent: 'claude', prompt: 'Say hello', toolset: 'all' })
  check('with every tool on offer, a question that needs none uses none', of(claudeHello.events, 'tool_call').length === 0 && text(claudeHello.events).includes('answering "Say hello"'), text(claudeHello.events))
  const claudePods = await prompt({ agent: 'claude', prompt: 'Why are the pods in my OpenShift project failing?', toolset: 'all' })
  check('and one about pods picks run_oc', of(claudePods.events, 'tool_call').map((e) => e.name).join() === 'run_oc,run_oc' && of(claudePods.events, 'approval_requested').length === 0, JSON.stringify(of(claudePods.events, 'tool_call')))

  const claudeNext = await prompt({ agent: 'claude', prompt: 'And again', conversation: claudePlain.conversation })
  check(
    "a follow-up for Claude continues Claude Code's own conversation",
    claudeNext.events.at(-1)?.session === claudeDone.session && text(claudeNext.events).endsWith('This continues an earlier conversation.'),
    JSON.stringify(claudeNext.events.at(-1)),
  )
  const moved = await prompt({ agent: 'claude', prompt: 'What did I ask you before this?', toolset: 'all', conversation: opening.conversation })
  check(
    'a session started with Copilot can be carried on with Claude, which is given it written out',
    text(moved.events).startsWith('This is the fake Claude Code. Before this you asked: "Say hello", then "What did I ask you before this?"'),
    text(moved.events),
  )
  const movedBack = await prompt({ prompt: 'And what did I ask in all?', toolset: 'all', conversation: opening.conversation })
  check(
    'and back with Copilot, which is given the message Claude answered too',
    types(movedBack.events).at(-1) === 'done' && text(movedBack.events).split('"What did I ask you before this?"').length === 3 && text(movedBack.events).endsWith('then "What did I ask you before this?".'),
    text(movedBack.events),
  )

  const claudeWrongModel = await prompt({ agent: 'claude', prompt: 'hi', modelId: 'no-such-model' })
  check('a model Claude does not have ends with an error event', claudeWrongModel.events.at(-1)?.code === 'model_not_found', JSON.stringify(claudeWrongModel.events))
  const unknownAgent = await prompt({ agent: 'hal', prompt: 'hi' })
  check('an unknown agent is refused with 400', unknownAgent.status === 400 && unknownAgent.body.error.includes('hal'), JSON.stringify(unknownAgent))

  const picked = await prompt({ prompt: 'Look at the repository list, then look around.', toolset: 'all', tools: ['list_repos'] })
  check('tools the person switched off are not offered', of(picked.events, 'tool_call').map((e) => e.name).join() === 'list_repos', JSON.stringify(of(picked.events, 'tool_call')))

  const wrongModel = await prompt({ prompt: 'hi', modelId: 'no-such-model' })
  check('unknown model ends with an error event', wrongModel.events.at(-1)?.type === 'error' && wrongModel.events.at(-1).code === 'model_not_found', JSON.stringify(wrongModel.events))

  const replay = await follow(plain.id)
  check('a finished run can be replayed', replay.length === plain.events.length)
  const unknown = await follow('does-not-exist')
  check('unknown prompt id yields one error event', unknown.length === 1 && unknown[0].code === 'unknown_prompt')

  console.log('pictures with a prompt')
  const uploadsFolder = join(workspace, 'uploads')
  const uploaded = () => (existsSync(uploadsFolder) ? readdirSync(uploadsFolder).sort() : [])
  const twoPictures = [
    { name: 'Login Error.png', dataUrl: PNG_DATA_URL },
    { name: 'image.png', dataUrl: JPEG_DATA_URL },
  ]
  const withPictures = await prompt({ prompt: 'Why does login fail?', images: twoPictures })
  const picturesAccepted = (await getJson(`/v1/sessions/${withPictures.conversation}`)).body
  const keptPictures = picturesAccepted.turns[0].images
  check(
    'pictures sent with a prompt are saved in the triage folder under names that can be typed',
    keptPictures.length === 2 && keptPictures[0].path === 'uploads/login-error.png' && /^uploads\/pasted-\d{4}-\d{2}-\d{2}-\d{6}\.jpg$/.test(keptPictures[1].path) && uploaded().length === 2,
    JSON.stringify({ keptPictures, uploaded: uploaded() }),
  )
  check(
    'what a picture is comes from its bytes: the one called image.png is kept as the JPEG it is',
    keptPictures[1].mimeType === 'image/jpeg' && keptPictures[0].mimeType === 'image/png' && readFileSync(join(workspace, keptPictures[0].path)).equals(Buffer.from(PNG_DATA_URL.split(',')[1], 'base64')),
    JSON.stringify(keptPictures),
  )
  check('the model is shown both pictures, as what they are', text(withPictures.events).startsWith('I was shown 2 pictures: image/png, image/jpeg.'), text(withPictures.events).slice(0, 200))
  check('what the person typed is kept apart from what the model is told about the pictures', picturesAccepted.turns[0].prompt === 'Why does login fail?' && text(withPictures.events).includes('answering "Why does login fail?"'), picturesAccepted.turns[0].prompt)
  const served = await fetch(`${base}/v1/workspace/uploads/login-error.png`)
  check(
    'the page is served a saved picture, as a picture',
    served.status === 200 && served.headers.get('content-type') === 'image/png' && served.headers.get('x-content-type-options') === 'nosniff' && Buffer.from(await served.arrayBuffer()).length === 70,
    `${served.status} ${served.headers.get('content-type')}`,
  )
  check(
    'and nothing else from the workspace under that address',
    (await fetch(`${base}/v1/workspace/uploads/..%2Ftriage-agent-fake-marker.tmp`)).status !== 200 && (await fetch(`${base}/v1/workspace/uploads/missing.png`)).status === 404,
  )
  const picturesLater = await prompt({ prompt: 'And the second one?', conversation: withPictures.conversation })
  check('a later message in the session still has the pictures of the first', text(picturesLater.events).startsWith('Earlier pictures still shown to me: 2.'), text(picturesLater.events).slice(0, 200))
  const sameName = await prompt({ prompt: 'This one too', images: [{ name: 'login error.PNG', dataUrl: PNG_DATA_URL }], conversation: withPictures.conversation })
  const sameNameKept = (await getJson(`/v1/sessions/${withPictures.conversation}`)).body.turns.at(-1).images
  check('a second picture of the same name gets a number and the first is left alone', sameNameKept[0]?.path === 'uploads/login-error-2.png' && uploaded().includes('login-error.png'), JSON.stringify(sameNameKept))
  check('and the model is shown the new one with the earlier two', /^I was shown 1 picture: image\/png\. Earlier pictures still shown to me: 2\./.test(text(sameName.events)), text(sameName.events).slice(0, 200))

  const beforeRefusal = uploaded().length
  const notPicture = await prompt({ prompt: 'Look', images: [{ name: 'fine.png', dataUrl: PNG_DATA_URL }, { name: 'notes.png', dataUrl: `data:image/png;base64,${Buffer.from('#!/bin/sh\necho hello\n').toString('base64')}` }] })
  check(
    'something that is not a picture is refused in words, and the picture that came with it is not kept',
    notPicture.status === 400 && notPicture.body.error === 'notes.png is not a PNG, JPEG, GIF or WebP picture.' && uploaded().length === beforeRefusal,
    JSON.stringify(notPicture),
  )
  const tooMany = await prompt({ prompt: 'Look', images: Array.from({ length: 11 }, (_, index) => ({ name: `shot-${index}.png`, dataUrl: PNG_DATA_URL })) })
  check('more than ten pictures in one message are refused', tooMany.status === 400 && tooMany.body.error === 'Attach at most 10 pictures to one message.' && uploaded().length === beforeRefusal, JSON.stringify(tooMany))

  // the most the page lets through: ten pictures of 10 MB each, which is 134 MB as text
  const largePng = Buffer.alloc(10 * 1024 * 1024)
  Buffer.from(PNG_DATA_URL.split(',')[1], 'base64').copy(largePng)
  const largeDataUrl = `data:image/png;base64,${largePng.toString('base64')}`
  const largest = await prompt({ prompt: 'Say hello', images: Array.from({ length: 10 }, (_, index) => ({ name: `Large ${index + 1}.png`, dataUrl: largeDataUrl })) })
  const largestKept = largest.conversation ? (await getJson(`/v1/sessions/${largest.conversation}`)).body.turns[0].images : []
  check(
    'ten pictures of 10 MB each, the most one message may carry, are taken and saved',
    types(largest.events ?? []).at(-1) === 'done' && largestKept.length === 10 && largestKept.every((kept) => kept.bytes === largePng.length) && uploaded().length === beforeRefusal + 10,
    JSON.stringify(largest).slice(0, 300),
  )
  check('a picture too large for a model is not shown to it, and the model is told so', /^I could not be shown uploads\/large-1\.png: it is 10\.0 MB, and a model takes at most 3\.75 MB in one picture\./.test(text(largest.events ?? [])), text(largest.events ?? []).slice(0, 300))
  for (const kept of largestKept) rmSync(join(workspace, kept.path))
  const overTen = await prompt({ prompt: 'Look', images: [{ name: 'Huge.png', dataUrl: `${largeDataUrl}AAAAAAAAAAAAAAAA` }] })
  check('a picture over 10 MB is refused in words', overTen.status === 400 && overTen.body.error === 'Huge.png is larger than 10 MB.', JSON.stringify(overTen).slice(0, 300))
  const overAll = await prompt({ prompt: 'Look', images: Array.from({ length: 13 }, (_, index) => ({ name: `Large ${index + 1}.png`, dataUrl: largeDataUrl })) })
  check(
    'a message larger than the app reads at once is refused in words too, and nothing of it is kept',
    overAll.status === 413 && overAll.body.error === 'This message is larger than the app takes at once. Send fewer or smaller pictures.' && uploaded().length === beforeRefusal,
    JSON.stringify(overAll).slice(0, 300),
  )

  const claudePictures = await prompt({ agent: 'claude', prompt: 'What does this show?', images: [{ name: 'dialog.png', dataUrl: PNG_DATA_URL }] })
  check('Claude is handed the picture inside the message', text(claudePictures.events).startsWith('I was shown 1 picture: image/png.') && text(claudePictures.events).includes('answering "What does this show?"'), text(claudePictures.events).slice(0, 200))
  const claudeLater = await prompt({ agent: 'claude', prompt: 'And this?', images: [{ name: 'second dialog.png', dataUrl: JPEG_DATA_URL }], conversation: claudePictures.conversation })
  check('and again in a later message of its own conversation', text(claudeLater.events).startsWith('I was shown 1 picture: image/jpeg.'), text(claudeLater.events).slice(0, 200))
  rmSync(join(workspace, 'uploads', 'login-error-2.png'))
  const afterPictureGone = await prompt({ prompt: 'What did the first one show?', conversation: withPictures.conversation })
  check(
    'a picture deleted from the folder does not stop its session: the others are still shown',
    types(afterPictureGone.events).at(-1) === 'done' && text(afterPictureGone.events).startsWith('Earlier pictures still shown to me: 2.'),
    text(afterPictureGone.events).slice(0, 300),
  )
  const withTools = await prompt({ prompt: 'Say hello', toolset: 'all', images: [{ name: 'chart.png', dataUrl: PNG_DATA_URL }] })
  check('the pictures of a prompt that carries tools reach the model too', text(withTools.events).startsWith('I was shown 1 picture: image/png.') && text(withTools.events).includes('answering "Say hello"'), text(withTools.events).slice(0, 200))

  console.log('what an agent changed in a repository')
  // the repository may hold changes from the checks above: what counts is what is new after the fix
  const asItWas = (await getJson('/v1/workspace/changes?repo=checkout')).body
  const thereBefore = new Set((asItWas.repos[0]?.files ?? []).map((file) => file.path))
  check(
    'a repository answers with its commit and what is changed in it, without a problem',
    asItWas.repos.length === 1 && asItWas.repos[0].name === 'checkout' && asItWas.repos[0].problem === null && /^[0-9a-f]{7,}$/.test(asItWas.repos[0].commit ?? '') && !thereBefore.has('README.md') && !thereBefore.has('config/application.yml'),
    JSON.stringify(asItWas).slice(0, 600),
  )
  const theFix = await prompt({ prompt: 'Fix the pricing URL in checkout.', toolset: 'all', autoRun: true, repos: ['checkout'] })
  check(
    'the stand-in model reads a file, changes it, adds one and asks git what is different',
    of(theFix.events, 'tool_call').map((event) => event.name).join() === 'read_file,edit_file,write_file,triage_run_command' && of(theFix.events, 'tool_result').every((event) => event.outcome === 'ok'),
    JSON.stringify(of(theFix.events, 'tool_result')).slice(0, 600),
  )
  const nowChanged = (await getJson('/v1/workspace/changes?repo=checkout&repo=nowhere')).body
  const [inCheckout, nowhere] = nowChanged.repos
  const sinceTheFix = inCheckout.files.filter((file) => !thereBefore.has(file.path))
  check(
    'the app says what is different in the repository now: the file that was edited and the new one',
    sinceTheFix.map((file) => `${file.status} ${file.path}`).join() === 'modified README.md,untracked config/application.yml' && inCheckout.problem === null,
    JSON.stringify(inCheckout).slice(0, 600),
  )
  check(
    'with the lines that were put in and taken out',
    sinceTheFix[0]?.diff?.includes('\n+Pricing is reached on port 8081.') && sinceTheFix[0].diff.startsWith('@@ ') &&
      sinceTheFix[1]?.diff === '@@ -0,0 +1,2 @@\n+pricing:\n+  url: http://pricing-service:8081\n' && sinceTheFix[1].additions === 2 && sinceTheFix[1].deletions === 0 &&
      inCheckout.additions === inCheckout.files.reduce((sum, file) => sum + (file.additions ?? 0), 0),
    JSON.stringify(inCheckout.files).slice(0, 800),
  )
  check(
    'a name that is no repository there is answered in words, and the others still answer',
    nowhere?.name === 'nowhere' && nowhere.files.length === 0 && nowhere.problem === 'There is no repository nowhere in the workspace folder.',
    JSON.stringify(nowhere),
  )
  const countsAlone = (await getJson('/v1/workspace/changes?repo=checkout&diffs=false')).body.repos[0]
  check(
    'the counts can be asked for without the lines',
    countsAlone.files.length === inCheckout.files.length && countsAlone.files.every((file) => file.diff === null) && countsAlone.additions === inCheckout.additions && countsAlone.deletions === inCheckout.deletions,
    JSON.stringify(countsAlone).slice(0, 400),
  )
  const elsewhere = (await getJson(`/v1/workspace/changes?repo=${encodeURIComponent('../..')}&repo=${encodeURIComponent('checkout/.git')}`)).body
  check('nothing outside the workspace folder is looked at', elsewhere.repos.length === 2 && elsewhere.repos.every((repo) => repo.problem && repo.files.length === 0), JSON.stringify(elsewhere))
  check('asking about no repository answers with none', JSON.stringify((await getJson('/v1/workspace/changes')).body) === '{"repos":[]}')
  // the repository as it was, for what comes after
  git(join(workspace, 'checkout'), 'checkout', '--', 'README.md')
  rmSync(join(workspace, 'checkout', 'config'), { recursive: true, force: true })
  const leftOver = (await getJson('/v1/workspace/changes?repo=checkout')).body.repos[0].files.map((file) => file.path)
  check('and with the fix taken out again, only what was there before is left', leftOver.join() === [...thereBefore].join(), JSON.stringify(leftOver))

  console.log('a pull request from what an agent changed')
  const inRepo = join(workspace, 'checkout')
  // a commit needs a name to sign with, and this machine may have none set
  git(inRepo, 'config', 'user.name', 'Test Person')
  git(inRepo, 'config', 'user.email', 'test@example.com')
  await prompt({ prompt: 'Fix the pricing URL in checkout.', toolset: 'all', autoRun: true, repos: ['checkout'] })
  const planAtFirst = (await getJson('/v1/workspace/repos/checkout/pull-request')).body
  const started = planAtFirst.branch
  check(
    'before anything is committed the plan says where the work started and that nothing is on its own branch yet',
    planAtFirst.problem === null && !!started && planAtFirst.base === started && planAtFirst.ownBranch === false && planAtFirst.changedFiles >= 2 && planAtFirst.pushed === false && planAtFirst.url === null &&
      planAtFirst.identity?.name === 'Test Person' && planAtFirst.identity?.email === 'test@example.com',
    JSON.stringify(planAtFirst),
  )
  const headAtFirst = git(inRepo, 'rev-parse', 'HEAD').trim()
  const ontoStarted = (await postJson(`/v1/workspace/repos/checkout/commit`, { branch: started, message: 'Point checkout at the pricing port', files: ['README.md'] })).body
  check('a commit onto the branch the work started from is refused in words, and nothing is committed', ontoStarted.done === false && !!ontoStarted.problem && git(inRepo, 'rev-parse', 'HEAD').trim() === headAtFirst, JSON.stringify(ontoStarted).slice(0, 400))
  const outsideFile = (await postJson(`/v1/workspace/repos/checkout/commit`, { branch: 'triage/outside', message: 'x', files: ['../outside-the-workspace.txt'] })).body
  check('a file outside the repository is refused, and no branch is made for it', outsideFile.done === false && !!outsideFile.problem && git(inRepo, 'branch', '--list', 'triage/outside').trim() === '', JSON.stringify(outsideFile).slice(0, 400))
  const notOwn = (await postJson(`/v1/workspace/repos/checkout/push`, {})).body
  check('a branch the app did not make is not pushed', notOwn.done === false && !!notOwn.problem, JSON.stringify(notOwn).slice(0, 400))
  const committed = (await postJson(`/v1/workspace/repos/checkout/commit`, {
    branch: 'triage/pricing-port',
    message: 'Point checkout at the pricing port\n\nPricing answers on 8081, not 8080.',
    files: ['README.md', 'config/application.yml'],
  })).body
  check(
    'the chosen files are committed to a new branch, and the plan says which branch the pull request goes to',
    committed.done === true && committed.problem === null && committed.plan.branch === 'triage/pricing-port' && committed.plan.ownBranch === true && committed.plan.base === started &&
      committed.plan.unpushed === 1 && committed.plan.commits[0]?.subject === 'Point checkout at the pricing port' && committed.plan.pushed === false,
    JSON.stringify(committed).slice(0, 800),
  )
  check(
    'on disk: the new branch is checked out, the commit is signed by the person, and the started branch did not move',
    git(inRepo, 'branch', '--show-current').trim() === 'triage/pricing-port' && git(inRepo, 'log', '-1', '--format=%an <%ae> %s').trim() === 'Test Person <test@example.com> Point checkout at the pricing port' &&
      git(inRepo, 'rev-parse', started).trim() === headAtFirst && git(inRepo, 'show', '--stat', '--format=', 'HEAD').includes('config/application.yml'),
    git(inRepo, 'log', '-2', '--format=%an <%ae> %s'),
  )
  check('what was not chosen is still uncommitted', committed.plan.changedFiles === thereBefore.size, `${committed.plan.changedFiles} against ${thereBefore.size}`)
  check('nothing has left the machine yet', git(remote, 'branch', '--list', 'triage/pricing-port').trim() === '')
  const changesOnOwn = (await getJson('/v1/workspace/changes?repo=checkout&diffs=false')).body.repos[0]
  check('the changes of the repository say a commit waits to be pushed on a branch of its own', changesOnOwn.unpushed === 1 && changesOnOwn.ownBranch === true, JSON.stringify(changesOnOwn).slice(0, 300))
  const pushedNow = (await postJson(`/v1/workspace/repos/checkout/push`, {})).body
  check(
    'the push sends that branch and no other',
    pushedNow.done === true && pushedNow.problem === null && pushedNow.plan.pushed === true && pushedNow.plan.unpushed === 0 &&
      git(remote, 'branch', '--list', 'triage/pricing-port').trim() !== '' && git(remote, 'log', '-1', '--format=%s', 'triage/pricing-port').trim() === 'Point checkout at the pricing port',
    JSON.stringify(pushedNow).slice(0, 800),
  )
  check(
    'a server whose pages the app does not know gets no address, and the plan carries the title and the description to paste',
    pushedNow.plan.url === null && pushedNow.plan.remote.kind === 'unknown' && pushedNow.plan.title === 'Point checkout at the pricing port' && pushedNow.plan.description === 'Pricing answers on 8081, not 8080.',
    JSON.stringify(pushedNow.plan).slice(0, 600),
  )
  check('no answer carries the folder of the remote with a login in it', !/\/\/[^/\s]*@/.test(JSON.stringify([committed, pushedNow])))
  const noSuch = (await getJson('/v1/workspace/repos/nowhere/pull-request')).body
  check('a name that is no repository is answered in words', !!noSuch.problem && noSuch.branch === null, JSON.stringify(noSuch))
  // the repository back on the branch it was on, for what comes after
  git(inRepo, 'switch', '-q', started)
  git(inRepo, 'branch', '-q', '-D', 'triage/pricing-port')
  git(remote, 'branch', '-q', '-D', 'triage/pricing-port')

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

  console.log('a Claude that is not ready')
  const signedOutBridge = startFakeBridge('signed-out')
  const signedOut = await waitFor('the window with a signed-out Claude', async () => {
    const s = await status()
    return s.connected && agentIn(s, 'copilot').available ? s : null
  })
  check(
    'Claude is listed as not available, with what to do about it',
    agentIn(signedOut, 'claude').available === false && agentIn(signedOut, 'claude').problem.includes('sign in') && agentIn(signedOut, 'claude').details.signedIn === false,
    JSON.stringify(agentIn(signedOut, 'claude')),
  )
  const toSignedOut = await prompt({ agent: 'claude', prompt: 'hello' })
  check("a prompt for it is refused with 409 and Claude's own reason", toSignedOut.status === 409 && toSignedOut.body.error.includes('sign in'), JSON.stringify(toSignedOut))
  check('Copilot is not affected', types((await prompt({ prompt: 'hello' })).events).at(-1) === 'done')
  const refresh = await fetch(`${base}/v1/agents/refresh`, { method: 'POST' })
  check('the page can ask the agents for their state again', refresh.status === 204, String(refresh.status))
  signedOutBridge.kill('SIGKILL')
  await waitFor('bridge to go offline', async () => (await status()).connected === false)

  console.log('a session with Devin, started from what the prompt box holds')
  let devinSession
  {
    const inspect = async () => (await fetch(`${devinBase}/_inspect`)).json()
    const stage = (id, wanted, extra = () => true) =>
      waitFor(`the Devin session to be ${wanted}`, async () => {
        const now = (await getJson(`/v1/devin/triages/${id}`)).body
        return now.stage === wanted && extra(now) ? now : null
      })
    const devinStatus = (await getJson('/v1/devin/status?check=true')).body
    check('Devin is set up, reachable, and known to be a stand-in', devinStatus.configured && devinStatus.reachable === true && devinStatus.standIn === true, JSON.stringify(devinStatus))

    const nothing = await postJson('/v1/devin/triages', { issue: 'Checkout pods crash on start', images: [], repos: [], cluster: {}, playbook: { mode: 'NONE' }, reviewBeforeSending: true })
    check('with no repository and no namespace Devin has nothing to work from, and the app says so', nothing.status === 400 && /repository or a namespace/.test(nothing.body?.error ?? ''), JSON.stringify(nothing))

    // what the page sends for a repository picked in the box that Devin cannot clone: its copy in the workspace
    const skill = '1. Read the previous log of the container.\n2. Compare the config map with the values file.'
    const started = await postJson('/v1/devin/triages', {
      issue: 'Checkout pods crash on start in UAT since this morning',
      images: [],
      repos: [{ repo: 'local/checkout', branch: 'main', role: 'CODE', devinHasAccess: false, localPath: join(workspace, 'checkout') }],
      cluster: { context: 'demo', namespace: 'demo', workload: 'checkout', since: '1h' },
      playbook: { mode: 'GENERATE' },
      reviewBeforeSending: true,
      mode: 'fast',
      skills: [
        { name: 'Crash loop', body: skill },
        { name: 'Empty', body: ' ' },
      ],
    })
    check('the session is accepted at once', started.status === 202 && started.body?.stage === 'GATHERING', JSON.stringify(started).slice(0, 300))
    const id = started.body.id
    check('the skills ride along with the request, an empty one dropped', JSON.stringify(started.body.request.skills.map((item) => item.name)) === '["Crash loop"]', JSON.stringify(started.body.request.skills))
    const review = await stage(id, 'REVIEW')
    check('it stops for review before anything is sent', !review.session && review.evidence.length > 3 && review.attachments.length === 0, `${review.evidence.length} files`)
    check('the picked repository was packaged from its copy on this Mac', review.evidence.some((item) => item.kind === 'REPOSITORY' && item.ok), review.evidence.map((item) => `${item.kind} ${item.name}`).join())
    check('nothing has reached Devin yet', (await inspect()).sessions.length === 0)
    check('a message is refused while there is no session', (await postJson(`/v1/devin/triages/${id}/messages`, { message: 'hello' })).status === 409)

    await postJson(`/v1/devin/triages/${id}/launch`, {})
    const asked = await stage(id, 'NEEDS_YOU', (now) => now.requests.some((request) => request.status === 'PENDING'))
    const received = (await inspect()).sessions[0]
    check('Devin gets the skill in its prompt, under its own heading', received.prompt.includes('## Skills the person attached') && received.prompt.includes(`### Crash loop\n${skill}`), received.prompt.slice(-700))
    check('and the mode picked where another agent has its model', received.devin_mode === 'fast', String(received.devin_mode))
    check(
      'Devin is asked to keep its plan in the structured output, since its API shows no steps',
      received.prompt.includes('## Keep the person posted') && !!received.structured_output_schema?.properties?.progress,
      Object.keys(received.structured_output_schema?.properties ?? {}).join(),
    )
    const plan = asked.progress?.steps ?? []
    check(
      'the session shows the plan Devin reports and the step it is on',
      plan.length >= 3 && plan[0].status === 'done' && plan.some((step) => step.status === 'in_progress') && !!asked.progress.now,
      JSON.stringify(asked.progress),
    )
    check(
      'each step Devin started is in the conversation once, and its plan is not taken for an answer',
      asked.timeline.filter((entry) => entry.kind === 'progress').map((entry) => entry.text).join() === plan.filter((step) => step.status !== 'pending').map((step) => step.text).join() &&
        !asked.session.structuredOutput?.root_cause,
      JSON.stringify(asked.timeline.filter((entry) => entry.kind === 'progress')),
    )
    check(
      'the session says when it was last checked, and its link is in the conversation',
      asked.watch?.checks > 0 && !!asked.watch.checkedAt && asked.timeline.some((entry) => entry.text === `Devin session started: ${asked.session.url}`),
      JSON.stringify(asked.watch),
    )
    check(
      'Devin is told what this machine can run for it: read-only oc commands, and commands in a shell where the repository is',
      received.prompt.includes("## What the person's machine can run for you") && received.prompt.includes('\n- Read-only oc commands') && received.prompt.includes('\n- Shell commands') && received.prompt.includes('\ngrep -rn "<text>" checkout/\n') && devinStatus.shellCommands === true,
      received.prompt.split("## What the person's machine can run for you")[1]?.slice(0, 900),
    )
    const request = asked.requests.find((candidate) => candidate.status === 'PENDING')
    const refused = request.commands.filter((command) => !command.allowed)
    check('Devin asks this machine for more, and what the read-only rules refuse is marked', request.commands.length > 1 && refused.length === 1 && !!refused[0].reason, JSON.stringify(request.commands.map((command) => [command.line, command.allowed])))
    const ofKind = (commands, kind) => commands.filter((command) => command.kind === kind)
    const shellAsked = ofKind(request.commands, 'shell')
    const sends = shellAsked.find((command) => command.line.includes('-X POST'))
    check(
      'each command says which kind it is: a read-only oc command, or one for the shell',
      ofKind(request.commands, 'oc').length === 3 && shellAsked.length === 3 && shellAsked.every((command) => command.allowed) && refused[0].kind === 'oc',
      JSON.stringify(request.commands.map((command) => [command.kind, command.line])),
    )
    check(
      'a search and a call that only reads could run with a switch; a call that sends data always asks, and says why',
      shellAsked.filter((command) => command.risk === 'ask').length === 2 && sends?.risk === 'always_ask' && sends.riskReason === 'It sends data out' && !refused[0].risk,
      JSON.stringify(request.commands.map((command) => [command.line, command.risk, command.riskReason])),
    )
    // both switches on: the request still waits, because one of its commands always asks
    const autoCollectOn = await postJson(`/v1/devin/triages/${id}/auto-collect`, { enabled: true })
    const autoRunOn = await postJson(`/v1/devin/triages/${id}/auto-run`, { enabled: true })
    check(
      'with both switches on, a request that holds a command that always asks still waits, and nothing has run',
      autoCollectOn.status === 200 && autoRunOn.status === 200 && autoRunOn.body.autoCollect === true && autoRunOn.body.autoRun === true &&
        autoRunOn.body.requests.find((candidate) => candidate.id === request.id)?.status === 'PENDING' && (await inspect()).pings.length === 0,
      JSON.stringify({ status: autoRunOn.status, autoRun: autoRunOn.body?.autoRun, requests: autoRunOn.body?.requests?.map((candidate) => candidate.status), pings: (await inspect()).pings }),
    )
    await postJson(`/v1/devin/triages/${id}/requests/${request.id}/approve`, {})
    const question = await stage(id, 'NEEDS_YOU', (now) => now.requests.every((candidate) => candidate.status === 'SENT'))
    const ran = question.requests[0].commands
    check('after the approval only the allowed commands ran, and their output went back', ran.filter((command) => command.file).length === ran.length - 1 && !ran.find((command) => !command.allowed).file, JSON.stringify(ran.map((command) => [command.line, command.file])))
    const printed = async (command) => (command?.file ? (await fetch(`${base}/v1/devin/triages/${id}/evidence/${encodeURIComponent(command.file)}`)).text() : '')
    const [searched, called, sent] = await Promise.all(ofKind(ran, 'shell').map(printed))
    check(
      'the search ran in a shell, in the folder that holds the repositories, and its output says how it ended',
      searched.startsWith('$ grep ') && searched.includes('checkout/README.md:1:checkout service') && /\[exit code 0, \d+\.\d s\]\s*$/.test(searched),
      searched,
    )
    const pings = (await inspect()).pings.map((ping) => ping.method)
    check(
      'the calls with curl were made from this machine, the one that sends data only after the approval',
      pings.join() === 'GET,POST' && called.includes('"method":"GET"') && sent.includes('"method":"POST"') && /\[exit code 0, /.test(called),
      JSON.stringify({ pings, called, sent }),
    )
    check(
      'what the shell commands printed is kept with the session as files of their own',
      question.evidence.filter((item) => item.kind === 'COMMAND' && item.ok).length === 3 && ofKind(ran, 'shell').every((command) => command.ok === true),
      JSON.stringify(question.evidence.filter((item) => item.kind === 'COMMAND')),
    )
    const answered = (await inspect()).sessions[0].messages.findLast((message) => message.source === 'user' && message.message.startsWith('Here is the output you asked for'))
    check(
      'Devin gets one answer: each command with what it printed and how it ended, and the refused one with the reason',
      !!answered && answered.message.includes('$ grep -rnIi') && answered.message.includes('checkout/README.md:1:checkout service') && answered.message.includes('"status":"UP"') &&
        answered.message.includes('[exit code 0, ') && answered.message.includes('Not run: `oc get secret pricing-credentials -o yaml`'),
      answered?.message.slice(0, 1500),
    )
    const uploadsBefore = (await inspect()).uploads.length
    const notAPicture = await postJson(`/v1/devin/triages/${id}/messages`, { message: 'Look at this', images: [{ name: 'notes.pdf', dataUrl: 'data:application/pdf;base64,JVBERg==' }] })
    check('a reply with something that is not a picture is refused in words and nothing is sent', notAPicture.status === 400 && notAPicture.body.error.startsWith('notes.pdf is not a PNG') && (await inspect()).uploads.length === uploadsBefore, JSON.stringify(notAPicture))
    const replied = await postJson(`/v1/devin/triages/${id}/messages`, {
      message: `Yes, UAT only.\n\nFollow this skill: Crash loop\n\n${skill}`,
      images: [{ name: 'After the deploy.png', dataUrl: PNG_DATA_URL }],
    })
    check('a reply typed in the box is sent to Devin', replied.status === 200 && replied.body.timeline.some((entry) => entry.kind === 'user' && entry.text.startsWith('Yes, UAT only.')), JSON.stringify(replied).slice(0, 300))
    const afterReply = await inspect()
    const repliedMessage = afterReply.sessions[0].messages.findLast((message) => message.source === 'user' && message.message.startsWith('Yes, UAT only.'))
    const sentPicture = afterReply.uploads.at(-1)
    check(
      'a picture dropped on the reply is uploaded to Devin and goes with the message',
      afterReply.uploads.length === uploadsBefore + 1 && /^screenshot-\d+\.png$/.test(sentPicture?.name ?? '') && repliedMessage?.attachment_urls.length === 1 && repliedMessage.attachment_urls[0].endsWith(`/${sentPicture.name}`),
      JSON.stringify({ uploads: afterReply.uploads.slice(-2), urls: repliedMessage?.attachment_urls }),
    )
    check(
      'every upload says its length up front, which a gateway needs before it lets a body through',
      afterReply.uploads.length > 0 && afterReply.uploads.every((upload) => upload.said_length === upload.bytes) && !(afterReply.refused ?? []).some((upload) => upload.why),
      JSON.stringify({ uploads: afterReply.uploads, refused: afterReply.refused }),
    )
    check('and is kept with the session as a screenshot', replied.body.evidence.some((item) => item.kind === 'IMAGE' && item.description === 'Screenshot sent with a message (After the deploy.png)'), JSON.stringify(replied.body.evidence.filter((item) => item.kind === 'IMAGE')))
    // Devin refuses a message of 30,000 characters or more, and the stand-in does the same
    const pasted = `The whole log, as asked:\n${'ERROR payment step failed for order 12345 after 3 tries\n'.repeat(1300)}`.trim()
    const longReply = await postJson(`/v1/devin/triages/${id}/messages`, { message: pasted })
    const afterLong = await inspect()
    const longParts = afterLong.sessions[0].messages.filter((message) => message.source === 'user' && (message.message.startsWith('The whole log') || message.message.startsWith('[Part ')))
    check(
      'a message longer than Devin takes in one goes in parts that each fit, and none is refused',
      longReply.status === 200 && pasted.length > 60_000 && longParts.length === 3 && longParts.every((message) => message.message.length < 30_000) && afterLong.refusedMessages.length === 0,
      JSON.stringify({ status: longReply.status, parts: longParts.map((message) => message.message.length), refused: afterLong.refusedMessages }),
    )
    check(
      'the parts say where they stand, and the last one ends as the message ends',
      /wait for part 3 before you act on it\.\]$/.test(longParts[0]?.message ?? '') && (longParts[2]?.message ?? '').startsWith('[Part 3 of 3, continuing the message before this one.]') && (longParts[2]?.message ?? '').endsWith('after 3 tries'),
      JSON.stringify(longParts.map((message) => [message.message.slice(0, 60), message.message.slice(-60)])),
    )
    check('and the chat shows the message once, as it was written', longReply.body.timeline.filter((entry) => entry.kind === 'user' && entry.text === pasted).length === 1, JSON.stringify(longReply.body.timeline.filter((entry) => entry.kind === 'user').map((entry) => entry.text.length)))
    const done = await stage(id, 'DONE')
    check('the session ends with a diagnosis and a pull request', !!done.session.structuredOutput?.root_cause && done.session.pullRequests.length > 0, JSON.stringify(done.session).slice(0, 300))
    check('and with every step of the plan settled', done.progress.steps.length >= 3 && done.progress.steps.every((step) => step.status === 'done'), JSON.stringify(done.progress))
    const settled = await stage(id, 'DONE', (now) => !now.watch?.nextCheckAt)
    check('a session that is over is no longer checked', settled.watch.checks > 0 && !settled.watch.nextCheckAt, JSON.stringify(settled.watch))
    const listed = (await getJson('/v1/devin/triages')).body
    check('the session is in the list the sidebar reads', listed.some((item) => item.id === id && item.stage === 'DONE'))
    devinSession = id

    // nothing named: the deployments come from the deploy repository of the code repository, and
    // only their pods' logs are taken, though pricing and web run in the same namespace
    const ocBeforeScoped = ocInvocations().length
    const scoped = await postJson('/v1/devin/triages', {
      issue: 'Checkout pods crash on start',
      images: [],
      repos: [{ repo: 'local/checkout', branch: 'main', role: 'CODE', devinHasAccess: false, localPath: join(workspace, 'checkout') }],
      cluster: { context: 'demo', namespace: 'demo' },
      playbook: { mode: 'NONE' },
      reviewBeforeSending: true,
    })
    check('a session with no workload named is accepted', scoped.status === 202, JSON.stringify(scoped).slice(0, 300))
    const scopedReview = await stage(scoped.body.id, 'REVIEW')
    check('the deploy repository was cloned next to the code repository', existsSync(join(workspace, 'checkout-cd', 'k8s-cd/releases/test/demo/demo/values.yaml')))
    check('the deployment was read from it', JSON.stringify(scopedReview.request.cluster.workload) === '"deployment/checkout"' && scopedReview.timeline.some((entry) => entry.text.startsWith('Logs only from deployment/checkout, which checkout-cd deploys to demo')), JSON.stringify(scopedReview.timeline.map((entry) => entry.text)))
    check('and goes to Devin as files', scopedReview.request.repos.some((repo) => repo.role === 'DEPLOY' && repo.repo.endsWith('checkout-cd')) && scopedReview.evidence.some((item) => item.kind === 'REPOSITORY' && item.name.includes('checkout-cd')), scopedReview.evidence.map((item) => item.name).join())
    const scopedLogs = ocInvocations().slice(ocBeforeScoped).filter((line) => line.startsWith('logs '))
    check('logs were taken only from the pods of that deployment', scopedLogs.length > 0 && scopedLogs.every((line) => line.startsWith('logs checkout-')), JSON.stringify(scopedLogs))
    await postJson(`/v1/devin/triages/${scoped.body.id}/cancel`, {})
  }

  const policyBridge = startFakeBridge('mcp-blocked')
  await waitFor('the window under an MCP policy', async () => {
    const s = await status()
    return s.connected && agentIn(s, 'claude').available
  })
  const underPolicy = await prompt({ agent: 'claude', prompt: 'Why is checkout failing?', toolset: 'oc' })
  check(
    "an organization policy that keeps the app's tools from Claude is named as that",
    underPolicy.events.at(-1)?.code === 'claude_tools_blocked' && underPolicy.events.at(-1).message.includes('policy') && of(underPolicy.events, 'tool_call').length === 0,
    JSON.stringify(underPolicy.events),
  )
  check('and Claude still answers without tools', types((await prompt({ agent: 'claude', prompt: 'hello' })).events).at(-1) === 'done')
  policyBridge.kill('SIGKILL')
  await waitFor('bridge to go offline', async () => (await status()).connected === false)

  console.log('log monitoring')
  let watchBridge = startFakeBridge()
  await waitFor('a window', async () => (await status()).connected)
  const emptyBoard = await getJson('/v1/watches')
  check(
    'the board starts with nothing watched and says how often it looks',
    emptyBoard.status === 200 && emptyBoard.body.enabled === true && emptyBoard.body.pollSeconds === 3600 && emptyBoard.body.watches.length === 0 && emptyBoard.body.signals.length === 0,
    JSON.stringify(emptyBoard.body),
  )
  const ocBeforeWatch = ocInvocations().length
  const watched = await postJson('/v1/watches', { context: 'demo', cluster: 'demo.example', namespace: 'demo', patterns: ['slow answer from'] })
  const watchId = watched.body.id
  check(
    'a watch looks once when it is added and says how the namespace stands',
    watched.status === 201 && watched.body.state === 'ok' && watched.body.pods === 3 && watched.body.unhealthy === 1 && watched.body.open === 5 && watched.body.checkedAt,
    JSON.stringify(watched.body),
  )
  const firstLook = ocInvocations().slice(ocBeforeWatch)
  check(
    'the look is a handful of commands that read and end, each naming the namespace and the login',
    firstLook.length === 6 &&
      firstLook.every((line) => /^(get pods|get events|logs \S+) /.test(line) && line.includes('-n demo') && line.includes('--context demo') && !/(^| )(-f|--follow|-w|--watch)( |=|$)/.test(line)) &&
      firstLook.filter((line) => line.startsWith('logs ')).every((line) => line.includes('--tail=')),
    JSON.stringify(firstLook),
  )
  const board = (await getJson('/v1/watches')).body
  const crash = board.signals.find((signal) => signal.kind === 'crash_loop')
  check(
    'a crash loop is the loudest signal and carries the pod, the events about it and the log before the restart',
    board.signals[0].id === crash?.id &&
      crash.severity === 'critical' &&
      crash.title === 'checkout is crash looping (7 restarts)' &&
      crash.workload === 'checkout' &&
      crash.container === 'checkout' &&
      crash.samples[0].includes('CrashLoopBackOff') &&
      crash.samples.some((line) => line.startsWith('BackOff pod/checkout-')) &&
      crash.samples.some((line) => line.startsWith('Unhealthy pod/checkout-')) &&
      crash.samples.includes('before the last restart, checkout wrote:') &&
      crash.samples.includes('java.net.ConnectException: Connection refused: pricing-service:8080'),
    JSON.stringify(crash),
  )
  check(
    'events that only repeat it are not signals of their own, and the one about something else is',
    !board.signals.some((signal) => signal.kind === 'probe_failed') && board.signals.filter((signal) => signal.kind === 'event').length === 1 && board.signals.find((signal) => signal.kind === 'event').title.startsWith('FailedCreate on web-6c9d8f7b5'),
    JSON.stringify(board.signals.map((signal) => signal.kind)),
  )
  const trace = board.signals.find((signal) => signal.kind === 'error' && signal.title.includes('Could not price the cart'))
  const single = (from) => from.signals.find((signal) => signal.kind === 'error' && signal.title.includes('Readiness check failed'))
  check(
    'an error with a stack trace is a warning that carries the trace, and a single error line is quiet',
    trace?.severity === 'warning' && trace.samples.length === 4 && trace.samples[2].includes('PricingClient.java:42') && trace.pod.startsWith('checkout-') && single(board)?.severity === 'info' && single(board).count === 1,
    JSON.stringify([trace, single(board)]),
  )
  const own = board.signals.find((signal) => signal.kind === 'pattern')
  check('a line that matches a pattern of the person raises a signal though it is no error', own?.severity === 'warning' && own.workload === 'pricing' && own.title.includes('slow answer from tax-service'), JSON.stringify(own))
  check('the count for the sidebar leaves out what is quiet', board.attention === 4 && board.signals.length === 5, `${board.attention} of ${board.signals.length}`)
  const logPage = (await getJson(`/v1/watches/${watchId}/logs`)).body
  check(
    'the log holds what every pod wrote, numbered, with the lines of an error marked',
    logPage.lines.length === 11 && logPage.last === 11 && logPage.lines.every((line, index) => line.seq === index + 1) && logPage.pods.length === 3 && logPage.lines.filter((line) => line.error).length === 5,
    JSON.stringify(logPage.lines.map((line) => `${line.seq}:${line.error}`)),
  )
  check(
    'a credential a pod logged is masked before it is kept anywhere',
    JSON.stringify(logPage).includes('PRICING_API_KEY=[redacted]') && !JSON.stringify(logPage).includes('pk_live_') && !JSON.stringify(board).includes('pk_live_') && !readFileSync(join(home, 'watches.json'), 'utf8').includes('pk_live_'),
  )
  check('the watches are kept in a file only its owner can read', (statSync(join(home, 'watches.json')).mode & 0o777) === 0o600)

  const ocBeforeSecond = ocInvocations().length
  // the stand-in stamps its lines to the second, and a line read twice is kept once: let a second pass
  await sleep(1100)
  const looked = await postJson(`/v1/watches/${watchId}/check`, {})
  const second = (await getJson('/v1/watches')).body
  check(
    'looking again counts the same fault up on its signal and raises nothing twice',
    looked.status === 200 && second.signals.length === board.signals.length && single(second).count === 2 && second.signals.find((signal) => signal.id === trace.id).count === 1 && second.signals.find((signal) => signal.id === crash.id).count === 1,
    JSON.stringify(second.signals.map((signal) => `${signal.kind}:${signal.count}`)),
  )
  const secondLook = ocInvocations().slice(ocBeforeSecond)
  check(
    'each log is read from where the look before stopped, and the log before the restart only once per restart',
    secondLook.filter((line) => line.startsWith('logs ')).length === 3 && secondLook.filter((line) => line.startsWith('logs ')).every((line) => line.includes('--since-time')) && !secondLook.some((line) => line.includes('--previous')),
    JSON.stringify(secondLook),
  )
  const tail = (await getJson(`/v1/watches/${watchId}/logs?after=${logPage.last}`)).body
  check('the page can ask for the lines after the ones it has', tail.lines.length === 1 && tail.lines[0].seq === 12 && tail.last === 12, JSON.stringify(tail))
  const onePod = (await getJson(`/v1/watches/${watchId}/logs?pod=${logPage.pods.find((name) => name.startsWith('pricing-'))}`)).body
  check('or for one pod alone', onePod.lines.length === 3 && onePod.lines.every((line) => line.pod.startsWith('pricing-')), JSON.stringify(onePod.lines))

  const detail = await getJson(`/v1/signals/${crash.id}`)
  check(
    'a signal carries the message a session about it starts from: what was seen, and where to look',
    detail.status === 200 &&
      detail.body.prompt.startsWith('Triage: checkout is crash looping (7 restarts)\n') &&
      detail.body.prompt.includes('-n demo --context demo') &&
      detail.body.prompt.includes('CrashLoopBackOff') &&
      detail.body.watch.id === watchId &&
      !/token|sha256~|https:\/\//.test(detail.body.prompt),
    detail.body.prompt,
  )
  const fromSignal = await prompt({ prompt: detail.body.prompt, toolset: 'all', clusters: ['demo'] })
  check(
    'a session started from it is named after the signal and looks at the cluster',
    types(fromSignal.events).at(-1) === 'done' && of(fromSignal.events, 'tool_call').some((call) => call.name === 'run_oc') && (await getJson('/v1/sessions')).body.sessions.find((session) => session.id === fromSignal.conversation)?.title === 'Triage: checkout is crash looping (7 restarts)',
    JSON.stringify(types(fromSignal.events)),
  )
  const triagedSignal = await postJson(`/v1/signals/${crash.id}/state`, { state: 'triaged', session: `bridge:${fromSignal.conversation}` })
  const third = (await getJson('/v1/watches')).body
  check(
    'the signal remembers its session, leaves the count and goes below what is open',
    triagedSignal.status === 200 && triagedSignal.body.state === 'triaged' && triagedSignal.body.session === `bridge:${fromSignal.conversation}` && third.attention === 3 && third.signals.at(-1).id === crash.id && third.watches[0].open === 4,
    JSON.stringify(third.signals.map((signal) => `${signal.kind}:${signal.state}`)),
  )
  const dismissed = await postJson(`/v1/signals/${own.id}/state`, { state: 'dismissed' })
  check('a signal can be dismissed and opened again', dismissed.body.state === 'dismissed' && (await postJson(`/v1/signals/${own.id}/state`, { state: 'open' })).body.state === 'open')
  check(
    'a state that is none, and a signal that does not exist, are refused',
    (await postJson(`/v1/signals/${crash.id}/state`, { state: 'closed' })).status === 400 && (await getJson('/v1/signals/s_nothing')).status === 404 && (await postJson('/v1/signals/s_nothing/state', { state: 'open' })).status === 404,
  )

  const notANamespace = await postJson('/v1/watches', { context: 'demo', namespace: 'Not A Namespace' })
  const asAFlag = await postJson('/v1/watches', { context: '--kubeconfig=/etc/passwd', namespace: 'demo' })
  const twice = await postJson('/v1/watches', { context: 'demo', namespace: 'demo' })
  const badPattern = await postJson('/v1/watches', { context: 'demo', namespace: 'other', patterns: ['(unclosed'] })
  check(
    'what cannot be watched is refused in words, and nothing is run for it',
    notANamespace.status === 400 &&
      notANamespace.body.error.includes('not a namespace name') &&
      asAFlag.status === 400 &&
      asAFlag.body.error.includes('not the name of a cluster login') &&
      twice.status === 400 &&
      twice.body.error.includes('already watched') &&
      badPattern.status === 400 &&
      badPattern.body.error.includes('not a regular expression') &&
      !ocInvocations().some((line) => line.includes('kubeconfig') || line.includes('Not A Namespace')),
    JSON.stringify([notANamespace.body, asAFlag.body, twice.body, badPattern.body]),
  )
  const narrowed = await postJson('/v1/watches', { context: 'demo', cluster: 'demo.example', namespace: 'demo', selector: 'app=pricing' })
  check(
    'a selector narrows a watch to some workloads: their pods, and no trouble of the others',
    narrowed.status === 201 && narrowed.body.pods === 1 && narrowed.body.unhealthy === 0 && narrowed.body.selector === 'app=pricing' && narrowed.body.open === 0,
    JSON.stringify(narrowed.body),
  )
  check('a watch can be removed', (await fetch(`${base}/v1/watches/${narrowed.body.id}`, { method: 'DELETE' })).status === 204 && (await getJson('/v1/watches')).body.watches.length === 1)
  const ocBeforePause = ocInvocations().length
  const paused = await postJson(`/v1/watches/${watchId}/pause`, { paused: true })
  check('a paused watch says so and runs nothing', paused.body.state === 'paused' && paused.body.paused === true && ocInvocations().length === ocBeforePause, JSON.stringify(paused.body))
  const resumed = await postJson(`/v1/watches/${watchId}/pause`, { paused: false })
  check('taking it up again looks at once', resumed.body.state === 'ok' && ocInvocations().length > ocBeforePause, JSON.stringify(resumed.body))
  check(
    'the watches are refused to another web page, to read and to change',
    (await fetch(`${base}/v1/watches`, { headers: { Origin: 'https://evil.example' } })).status === 403 &&
      (await postJson('/v1/watches', { context: 'demo', namespace: 'stolen' }, { Origin: 'https://evil.example' })).status === 403 &&
      (await fetch(`${base}/v1/watches/${watchId}`, { method: 'DELETE', headers: { Origin: 'https://evil.example' } })).status === 403 &&
      (await getJson('/v1/watches')).body.watches.length === 1,
  )
  watchBridge.kill('SIGKILL')
  await waitFor('bridge to go offline', async () => (await status()).connected === false)

  console.log('sessions that are still there after a restart')
  let keptBridge = startFakeBridge()
  await waitFor('a window', async () => (await status()).connected)
  const kept = await prompt({ prompt: 'Investigate why checkout is failing.\nIt started this morning.', toolset: 'all' })
  await prompt({ prompt: 'Say hello', toolset: 'all', conversation: kept.conversation })
  const keptList = await getJson('/v1/sessions')
  const line = keptList.body.sessions.find((session) => session.id === kept.conversation)
  check(
    'a session is listed with its title, its state and how much was said',
    keptList.status === 200 && line?.title === 'Investigate why checkout is failing.' && line.messages === 2 && line.state === 'answered' && line.agent === 'Copilot',
    JSON.stringify(line),
  )
  check('newest first, with where they are kept', keptList.body.sessions[0].id === kept.conversation && keptList.body.folder === join(home, 'sessions'), JSON.stringify(keptList.body.folder))
  const file = await waitFor('the session to be written down', () => {
    const written = onDisk(kept.conversation)
    return written?.turns.length === 2 && written.turns[1].events.at(-1)?.type === 'done' ? written : null
  })
  check('each session is one file that only its owner can read', (statSync(sessionFile(kept.conversation)).mode & 0o777) === 0o600 && (statSync(join(home, 'sessions')).mode & 0o777) === 0o700)
  check(
    'the file holds what was asked, what was shown and what the model was told',
    file.summary.id === kept.conversation && file.turns[0].prompt.startsWith('Investigate why checkout is failing.') && file.turns[0].events.some((event) => event.type === 'findings') && file.transcript.length > 2,
    JSON.stringify(file.summary),
  )
  const opened = await getJson(`/v1/sessions/${kept.conversation}`)
  check(
    'a session opens with every prompt and its events',
    opened.status === 200 && opened.body.activeTurn == null && opened.body.turns.length === 2 && opened.body.turns[0].id === kept.id && JSON.stringify(opened.body.turns[0].events) === JSON.stringify(file.turns[0].events),
    JSON.stringify(opened.body.summary),
  )
  check(
    'when each thing happened is kept with it, so "Worked for" can be told later',
    opened.body.turns.every((turn) => turn.times.length === turn.events.length && turn.times.every((time, index) => index === 0 || time >= turn.times[index - 1])),
    JSON.stringify(opened.body.turns.map((turn) => turn.times)),
  )
  check('the pieces of an answer are kept as one text', of(opened.body.turns[1].events, 'chunk').length === 1 && text(opened.body.turns[1].events) === text((await getJson(`/v1/sessions/${kept.conversation}`)).body.turns[1].events))

  // a prompt that is waiting on an approval when the app is killed
  let waitingOn
  const cut = prompt({ prompt: 'Look around.', toolset: 'vscode' }, (id, event, _seen, conversation) => {
    waitingOn = { id, conversation, callId: event.callId }
  }).catch(() => null)
  await waitFor('the approval to be asked for', () => waitingOn)
  const whileWaiting = await getJson('/v1/sessions')
  check('a session that waits for the person says so in the list', whileWaiting.body.sessions.find((session) => session.id === waitingOn.conversation)?.state === 'waiting', JSON.stringify(whileWaiting.body.sessions[0]))
  const live = await getJson(`/v1/sessions/${waitingOn.conversation}`)
  check('opened while it answers, it names the prompt to follow and leaves its events to the stream', live.body.activeTurn === waitingOn.id && live.body.turns[0].events.length === 0, JSON.stringify(live.body))
  const busyDelete = await fetch(`${base}/v1/sessions/${waitingOn.conversation}`, { method: 'DELETE' })
  check('a session that is answering cannot be deleted', busyDelete.status === 409, String(busyDelete.status))
  await waitFor('the waiting prompt to be written down', () => onDisk(waitingOn.conversation)?.turns[0].events.some((event) => event.type === 'approval_requested'))

  keptBridge.kill('SIGKILL')
  await killApp(app)
  await cut
  app = await startApp()
  keptBridge = startFakeBridge()
  await waitFor('a window after the restart', async () => (await status()).connected)

  const afterRestart = await getJson('/v1/sessions')
  check(
    'after a restart the sessions are listed again',
    afterRestart.body.sessions.some((session) => session.id === kept.conversation && session.state === 'answered' && session.messages === 2),
    JSON.stringify(afterRestart.body.sessions.map((session) => `${session.title}:${session.state}`)),
  )
  check(
    'the session with Devin is listed again as well, so the sidebar is whole',
    (await getJson('/v1/devin/triages')).body.some((item) => item.id === devinSession && item.stage === 'DONE'),
  )
  check('the one the app was killed in is shown as interrupted', afterRestart.body.sessions.find((session) => session.id === waitingOn.conversation)?.state === 'interrupted')
  const interrupted = await getJson(`/v1/sessions/${waitingOn.conversation}`)
  check(
    'and it opens with what was shown, ending in a note that says what happened',
    interrupted.body.activeTurn == null && interrupted.body.turns[0].events.at(-1)?.code === 'interrupted' && interrupted.body.turns[0].events.some((event) => event.type === 'approval_requested'),
    JSON.stringify(interrupted.body.turns[0].events.map((event) => event.type)),
  )
  const reopened = await getJson(`/v1/sessions/${kept.conversation}`)
  check('a session opens after a restart as it was', JSON.stringify(reopened.body.turns) === JSON.stringify(opened.body.turns))
  const carriedOn = await prompt({ prompt: 'What did I ask you before this?', toolset: 'all', conversation: kept.conversation })
  check(
    'and it carries on: the model still has everything said before the restart',
    types(carriedOn.events).at(-1) === 'done' && text(carriedOn.events).includes('"Investigate why checkout is failing.') && text(carriedOn.events).includes('"Say hello"'),
    text(carriedOn.events),
  )
  const again = await prompt({ prompt: 'Say hello', toolset: 'all', conversation: waitingOn.conversation })
  check('the interrupted one can be carried on too', types(again.events).at(-1) === 'done', JSON.stringify(again))

  const deleted = await fetch(`${base}/v1/sessions/${kept.conversation}`, { method: 'DELETE' })
  const afterDelete = await getJson('/v1/sessions')
  check(
    'a session can be deleted: gone from the list and from the disk',
    deleted.status === 204 && !afterDelete.body.sessions.some((session) => session.id === kept.conversation) && !existsSync(sessionFile(kept.conversation)),
    `${deleted.status}`,
  )
  check('and it is gone for good', (await getJson(`/v1/sessions/${kept.conversation}`)).status === 404 && (await fetch(`${base}/v1/sessions/${kept.conversation}`, { method: 'DELETE' })).status === 404 && (await prompt({ prompt: 'hello', conversation: kept.conversation })).status === 404)
  const outside = join(home, 'bridge-token')
  const traversal = await fetch(`${base}/v1/sessions/..%2Fbridge-token`, { method: 'DELETE' })
  check('an id that is not one of ours never reaches a file', traversal.status >= 400 && existsSync(outside), String(traversal.status))
  const fromAPage = await fetch(`${base}/v1/sessions`, { headers: { Origin: 'https://evil.example' } })
  check('the list of sessions is refused to another web page', fromAPage.status === 403, String(fromAPage.status))

  const keptBoard = (await getJson('/v1/watches')).body
  check(
    'the watch and its signals are there after the restart as well, the triaged one still with its session',
    keptBoard.watches.length === 1 && keptBoard.watches[0].id === watchId && keptBoard.signals.length === 5 && keptBoard.signals.find((signal) => signal.id === crash.id)?.session === `bridge:${fromSignal.conversation}`,
    JSON.stringify(keptBoard.signals.map((signal) => `${signal.kind}:${signal.state}`)),
  )
  const lookedAfter = await postJson(`/v1/watches/${watchId}/check`, {})
  const afterBoard = (await getJson('/v1/watches')).body
  check(
    'the same fault found after the restart is the same signal, not a new one',
    lookedAfter.body.state === 'ok' && afterBoard.signals.length === 5 && afterBoard.signals.find((signal) => signal.id === crash.id)?.state === 'triaged',
    JSON.stringify(afterBoard.signals.map((signal) => `${signal.kind}:${signal.state}:${signal.count}`)),
  )
  const unwatched = await fetch(`${base}/v1/watches/${watchId}`, { method: 'DELETE' })
  const emptied = (await getJson('/v1/watches')).body
  check(
    'removing a watch takes its signals with it, from the board and from the disk',
    unwatched.status === 204 && emptied.watches.length === 0 && emptied.signals.length === 0 && (await fetch(`${base}/v1/watches/${watchId}`, { method: 'DELETE' })).status === 404 && JSON.parse(readFileSync(join(home, 'watches.json'), 'utf8')).signals.length === 0,
    JSON.stringify(emptied),
  )
  keptBridge.kill('SIGKILL')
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
