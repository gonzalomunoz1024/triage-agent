#!/usr/bin/env node
// A stand-in for Devin's v3 API and an OAuth2 token endpoint, for trying the Devin flow with no
// Devin account. It follows the shapes in Devin's public v3 docs; it is not Devin.
//
//   node scripts/fake-devin.mjs                 # listens on 127.0.0.1:8791
//   ./scripts/run.sh --triage.devin.base-url=http://127.0.0.1:8791 --triage.devin.org-id=org-demo \
//       --triage.devin.oauth.token-url=http://127.0.0.1:8791/oauth2/token \
//       --triage.devin.oauth.client-id=demo --triage.devin.oauth.client-secret=demo
//
// A session goes: new → running (reads the evidence) → waiting_for_user (asks one question) →
// after your reply, running → finished with a structured answer and a pull request.
// GET /_inspect shows what was received; uploads are kept under FAKE_DEVIN_DIR (default /tmp/fake-devin).
import { createServer } from 'node:http'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { randomBytes } from 'node:crypto'

const PORT = Number(process.env.FAKE_DEVIN_PORT ?? 8791)
const DIR = process.env.FAKE_DEVIN_DIR ?? '/tmp/fake-devin'
const STEP_MS = Number(process.env.FAKE_DEVIN_STEP_MS ?? 2500)
mkdirSync(DIR, { recursive: true })

const tokens = new Set()
const uploads = []
const playbooks = new Map()
const sessions = new Map()
const id = (prefix) => `${prefix}-${randomBytes(6).toString('hex')}`
const now = () => Math.floor(Date.now() / 1000)

function send(res, status, body) {
  res.writeHead(status, { 'Content-Type': 'application/json' })
  res.end(JSON.stringify(body))
}

function read(req) {
  return new Promise((resolve) => {
    const chunks = []
    req.on('data', (chunk) => chunks.push(chunk))
    req.on('end', () => resolve(Buffer.concat(chunks)))
  })
}

function say(session, message) {
  session.messages.push({ event_id: id('evt'), source: 'devin', message, created_at: now() })
}

/** Moves a session along its script, based on time. */
function advance(session) {
  const age = Date.now() - session.phaseStart
  if (session.phase === 'new' && age > STEP_MS) {
    session.phase = 'reading'
    session.phaseStart = Date.now()
    say(session, `Reading MANIFEST.md and ${session.attachment_urls.length} attachment(s). Starting with the logs of the crashed run.`)
  } else if (session.phase === 'reading' && age > STEP_MS) {
    session.phase = 'question'
    session.phaseStart = Date.now()
    say(
      session,
      'The previous run of checkout ends with `Connection refused: pricing-service:8080`. The deploy repository sets ' +
        '`PRICING_URL` to port 8080 for this environment. **Did the pricing service move to another port recently?**',
    )
  } else if (session.phase === 'working' && age > STEP_MS) {
    session.phase = 'finished'
    session.phaseStart = Date.now()
    say(session, 'Opened a pull request that points PRICING_URL at port 8081 for UAT, and rendered the chart to check it.')
    session.pull_requests = [{ pr_url: 'https://github.example/acme/App-123-checkout-cd/pull/42', pr_state: 'open' }]
    session.structured_output = {
      summary: 'Checkout cannot reach pricing because UAT values still point at port 8080.',
      root_cause:
        'pricing-service moved to port 8081, but k8s-cd/releases/test/uat/east/values.yaml sets PRICING_URL to ' +
        'http://pricing-service:8080, so checkout fails its readiness check and restarts.',
      category: 'config',
      confidence: 86,
      evidence: [
        'logs-previous-checkout: ERROR java.net.ConnectException: Connection refused: pricing-service:8080',
        'events: Readiness probe failed: connection refused',
        'repo-acme__App-123-checkout-cd.zip: k8s-cd/releases/test/uat/east/values.yaml PRICING_URL: http://pricing-service:8080',
      ],
      suspected_files: ['acme/App-123-checkout-cd:k8s-cd/releases/test/uat/east/values.yaml'],
      fix: 'Point PRICING_URL at port 8081 in the UAT values.',
      fix_repo: 'acme/App-123-checkout-cd',
      pull_request_url: 'https://github.example/acme/App-123-checkout-cd/pull/42',
      verification: 'helm template for test/uat/east renders PRICING_URL=http://pricing-service:8081.',
      needs_human: '',
    }
  }
}

function view(session) {
  advance(session)
  const status = session.terminated ? 'exit' : session.phase === 'new' ? 'new' : 'running'
  const detail = session.terminated
    ? null
    : { new: null, reading: 'working', question: 'waiting_for_user', working: 'working', finished: 'finished' }[session.phase]
  return {
    session_id: session.session_id,
    url: `http://127.0.0.1:${PORT}/sessions/${session.session_id}`,
    title: session.title,
    status,
    status_detail: detail,
    tags: session.tags ?? [],
    org_id: session.org_id,
    created_at: session.created_at,
    updated_at: now(),
    acus_consumed: Math.round(((Date.now() - session.started) / 60000) * 10) / 10,
    pull_requests: session.pull_requests,
    structured_output: session.structured_output,
    playbook_id: session.playbook_id ?? null,
  }
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url, `http://${req.headers.host}`)
  const body = await read(req)

  if (url.pathname === '/oauth2/token' && req.method === 'POST') {
    const form = new URLSearchParams(body.toString())
    if (form.get('grant_type') !== 'client_credentials' || !form.get('client_id') || !form.get('client_secret')) {
      return send(res, 400, { error: 'invalid_client' })
    }
    const token = id('tok')
    tokens.add(token)
    return send(res, 200, { access_token: token, token_type: 'Bearer', expires_in: 3600 })
  }
  if (url.pathname === '/_inspect') {
    return send(res, 200, {
      uploads,
      playbooks: [...playbooks.values()],
      sessions: [...sessions.values()].map((s) => ({ ...s, prompt: s.prompt })),
    })
  }

  const match = url.pathname.match(/^\/v3\/organizations\/([^/]+)(\/.*)$/)
  if (!match) return send(res, 404, { detail: 'Not found' })
  const auth = req.headers.authorization ?? ''
  if (!auth.startsWith('Bearer ') || !(tokens.has(auth.slice(7)) || auth.slice(7) === 'static-demo-token')) {
    return send(res, 401, { detail: 'Invalid or expired token' })
  }
  const [, org, path] = match
  const json = () => JSON.parse(body.toString() || '{}')

  if (path === '/attachments' && req.method === 'POST') {
    const text = body.toString('latin1')
    const name = text.match(/filename="([^"]+)"/)?.[1] ?? 'file'
    const field = text.match(/name="([^"]+)"/)?.[1]
    if (field !== 'file') return send(res, 422, { detail: 'field "file" is required' })
    const attachmentId = id('att')
    writeFileSync(join(DIR, `${attachmentId}-${name}`), body)
    uploads.push({ attachment_id: attachmentId, name, bytes: body.length })
    return send(res, 200, { attachment_id: attachmentId, name, url: `http://127.0.0.1:${PORT}/files/${attachmentId}/${name}` })
  }
  if (path === '/playbooks' && req.method === 'POST') {
    const { title, body: text, macro } = json()
    if (!title || !text) return send(res, 422, { detail: 'title and body are required' })
    const playbook = { playbook_id: id('playbook'), title, body: text, macro: macro ?? null, access_type: 'org', org_id: org }
    playbooks.set(playbook.playbook_id, playbook)
    return send(res, 200, playbook)
  }
  if (path === '/playbooks' && req.method === 'GET') {
    return send(res, 200, { items: [...playbooks.values()], has_next_page: false, end_cursor: null, total: playbooks.size })
  }
  const playbookMatch = path.match(/^\/playbooks\/([^/]+)$/)
  if (playbookMatch && req.method === 'GET') {
    const playbook = playbooks.get(playbookMatch[1])
    return playbook ? send(res, 200, playbook) : send(res, 404, { detail: 'Playbook not found' })
  }
  if (path === '/sessions' && req.method === 'GET') {
    return send(res, 200, { items: [...sessions.values()].map(view), has_next_page: false, end_cursor: null })
  }
  if (path === '/sessions' && req.method === 'POST') {
    const request = json()
    if (!request.prompt) return send(res, 422, { detail: 'prompt is required' })
    const session = {
      ...request,
      attachment_urls: request.attachment_urls ?? [],
      session_id: id('devin'),
      org_id: org,
      created_at: now(),
      started: Date.now(),
      phase: 'new',
      phaseStart: Date.now(),
      messages: [{ event_id: id('evt'), source: 'user', message: request.prompt, created_at: now() }],
      pull_requests: [],
      structured_output: null,
    }
    sessions.set(session.session_id, session)
    return send(res, 200, view(session))
  }
  const sessionMatch = path.match(/^\/sessions\/([^/]+)(\/messages)?$/)
  if (sessionMatch) {
    const session = sessions.get(sessionMatch[1])
    if (!session) return send(res, 404, { detail: 'Session not found' })
    if (sessionMatch[2] && req.method === 'GET') {
      view(session)
      return send(res, 200, { items: session.messages, has_next_page: false, end_cursor: null, total: session.messages.length })
    }
    if (sessionMatch[2] && req.method === 'POST') {
      session.messages.push({ event_id: id('evt'), source: 'user', message: json().message, created_at: now() })
      if (session.phase === 'question') {
        session.phase = 'working'
        session.phaseStart = Date.now()
        say(session, 'Thanks, that confirms it. Changing the UAT values now.')
      }
      return send(res, 200, view(session))
    }
    if (req.method === 'GET') return send(res, 200, view(session))
    if (req.method === 'DELETE') {
      session.terminated = true
      return send(res, 200, view(session))
    }
  }
  return send(res, 404, { detail: 'Not found' })
})

server.listen(PORT, '127.0.0.1', () => console.log(`fake Devin on http://127.0.0.1:${PORT} (uploads in ${DIR})`))
