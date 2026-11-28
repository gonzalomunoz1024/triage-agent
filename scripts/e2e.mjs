#!/usr/bin/env node
// End-to-end check of the bridge path without VS Code or a cluster:
//   UI (this script) → backend jar → /ws/bridge → fake bridge (real BridgeClient, fake models) → back,
//   with scripts/fake-oc.sh standing in for the OpenShift CLI, and a git repository in a temporary
//   folder standing in for a git server.
// Both agents are driven: Copilot is a scripted model inside the fake bridge; Claude is the real
// Claude gateway running dist/fake-claude.js, which calls the app's tools over MCP as Claude Code does.
// Needs: backend/target/triage-agent-*.jar and triage-bridge/dist/fake-*.js (run scripts/build.sh).
import { execFileSync, spawn } from 'node:child_process'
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

try {
  start(
    'java',
    [
      '-jar',
      join(jarDir, jar),
      `--server.port=${port}`,
      `--triage.home=${home}`,
      `--triage.oc.path=${join(root, 'scripts/fake-oc.sh')}`,
      `--triage.workspace.dir=${workspace}`,
    ],
    { FAKE_OC_LOG: ocLog },
  )
  await waitFor('backend to start', async () => (await fetch(`${base}/v1/bridge/status`)).ok, 60_000)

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
  check('toolsets list everything first, then each group', toolsets.body.map((t) => t.id).join() === 'all,oc,repos,sample', JSON.stringify(toolsets.body))
  check('the oc toolset offers run_oc', toolsets.body[1].tools[0]?.name === 'run_oc')
  check(
    "without VS Code, everything is the app's own tools, and the sample tool is not among them",
    toolsets.body[0].choices.map((c) => `${c.name}:${c.source}:${c.approval}:${c.selected}`).join() ===
      'run_oc:app:none:true,list_repos:app:none:true,use_repo:app:none:true',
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
        'run_oc:app:none,list_repos:app:none,use_repo:app:none,triage_run_command:bridge:ask,copilot_readFile:vscode:none',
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
