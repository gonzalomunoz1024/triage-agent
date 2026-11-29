#!/usr/bin/env node
// A stand-in for Devin's v3 API and an OAuth2 token endpoint, for trying the Devin flow with no
// Devin account. It follows the shapes in Devin's public v3 docs; it is not Devin.
//
//   node scripts/fake-devin.mjs                 # listens on 127.0.0.1:8791
//   ./scripts/run.sh --triage.devin.base-url=http://127.0.0.1:8791 --triage.devin.org-id=org-demo \
//       --triage.devin.oauth.token-url=http://127.0.0.1:8791/oauth2/token \
//       --triage.devin.oauth.client-id=demo --triage.devin.oauth.client-secret=demo
//
// A session goes: new → running (reads the evidence) → waiting_for_user (asks the app to run commands
// on your machine with a triage-request block) → after the app answers, waiting_for_user again (asks
// you one question) → after your reply, running → finished with a structured answer and a pull request.
// It asks only for the kinds of command its prompt offers: read-only oc commands when the session has a
// namespace, and shell commands (a search in a checkout, and two calls with curl to GET and POST /_ping
// here, which stands in for a service only your machine can reach) unless they are switched off.
// GET /_inspect shows what was received; uploads are kept under FAKE_DEVIN_DIR (default /tmp/fake-devin).
//
// To try what a company gateway may do:
//   FAKE_DEVIN_GATEWAY=1   only sessions and messages are routed: uploads and playbooks answer 404,
//                          so the app sends the evidence as messages and puts the playbook in the prompt
//   FAKE_DEVIN_NO_PUSH=1   Devin cannot push: the answer carries a patch instead of a pull request
//   FAKE_DEVIN_NO_PROGRESS=1  Devin does not report its plan while it works: only its messages tell
//   FAKE_DEVIN_MAX_UPLOAD_KB=300  a gateway with a small request limit: a larger upload answers 413
//   FAKE_DEVIN_CHUNKED_UPLOADS=1  take an upload that does not say its length (Content-Length). By default
//                          it answers 413, as a gateway does that must know the size of a body up front
//   FAKE_DEVIN_FAIL_MESSAGES=25  the first 25 messages sent to a session answer 503, as while Devin is
//                          down: evidence sent as messages does not arrive and can be sent again later
//   FAKE_DEVIN_MAX_MESSAGE_CHARS=30000  the longest message a session takes, as Devin has it: a message
//                          of that many characters or more answers 400 (this is the default; 0 for no limit)
import { createServer } from 'node:http'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { randomBytes } from 'node:crypto'

const PORT = Number(process.env.FAKE_DEVIN_PORT ?? 8791)
const DIR = process.env.FAKE_DEVIN_DIR ?? '/tmp/fake-devin'
const STEP_MS = Number(process.env.FAKE_DEVIN_STEP_MS ?? 2500)
const GATEWAY = process.env.FAKE_DEVIN_GATEWAY === '1'
const NO_PUSH = process.env.FAKE_DEVIN_NO_PUSH === '1'
const NO_PROGRESS = process.env.FAKE_DEVIN_NO_PROGRESS === '1'
const MAX_UPLOAD_BYTES = Number(process.env.FAKE_DEVIN_MAX_UPLOAD_KB ?? 0) * 1024
const CHUNKED_UPLOADS = process.env.FAKE_DEVIN_CHUNKED_UPLOADS === '1'
const MAX_MESSAGE_CHARS = Number(process.env.FAKE_DEVIN_MAX_MESSAGE_CHARS ?? 30000)
let messagesToFail = Number(process.env.FAKE_DEVIN_FAIL_MESSAGES ?? 0)
const FENCE = '```'
const PATCH = `diff --git a/k8s-cd/releases/test/uat/east/values.yaml b/k8s-cd/releases/test/uat/east/values.yaml
--- a/k8s-cd/releases/test/uat/east/values.yaml
+++ b/k8s-cd/releases/test/uat/east/values.yaml
@@ -3,3 +3,3 @@
 env:
-  PRICING_URL: http://pricing-service:8080
+  PRICING_URL: http://pricing-service:8081
`
mkdirSync(DIR, { recursive: true })

const tokens = new Set()
const uploads = []
/** uploads turned away for their size */
const refused = []
// messages that were refused for their length
const refusedMessages = []
// the calls that commands made to /_ping, by method
const pings = []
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

const PLAN = ['Read the evidence', 'Find where checkout fails', 'Compare with the deploy values', 'Fix it and check the fix', NO_PUSH ? 'Write the change as a patch' : 'Open a pull request']

/** How far the plan is in each phase: the step in progress, and what Devin says it is doing. */
const PROGRESS = {
  reading: [0, 'Reading the logs of the crashed run'],
  request: [1, 'Waiting for output from your machine'],
  answered: [2, 'Comparing what the service listens on with the deploy values'],
  question: [2, 'Waiting to hear whether the pricing service moved'],
  working: [3, 'Changing PRICING_URL for UAT and rendering the chart'],
  finished: [PLAN.length, 'Done'],
}

/** The plan as Devin keeps it in its structured output while it works. */
function progress(phase) {
  const at = PROGRESS[phase]
  if (!at || NO_PROGRESS) return undefined
  return {
    now: at[1],
    steps: PLAN.map((text, index) => ({ text, status: index < at[0] ? 'done' : index === at[0] ? 'in_progress' : 'pending' })),
  }
}

/** What the structured output holds before Devin has an answer: only where it is. */
function soFar(phase) {
  const where = progress(phase)
  return where ? { summary: '', root_cause: '', category: 'unknown', confidence: 0, evidence: [], progress: where } : null
}

/**
 * What the prompt says the person's machine runs for Devin. Like Devin, the stand-in asks only for
 * what it was offered: the section lists each kind of command, and the first shell example names the
 * folder of a repository that is checked out there, when there is one.
 */
function offered(prompt) {
  const section = prompt.split("## What the person's machine can run for you")[1] ?? ''
  const folder = section.match(/^grep -rn "<text>" ([\w.-]+)\/$/m)?.[1]
  return { oc: section.includes('\n- Read-only oc commands'), shell: section.includes('\n- Shell commands'), folder }
}

/** The lines of the request, and the sentence that says why Devin wants them. */
function request(offer) {
  const why = []
  const lines = []
  if (offer.oc) {
    why.push('what the pricing service really listens on, and a longer tail of the crash')
    lines.push(
      'oc get service pricing-service -o yaml',
      'oc logs checkout-7d9f8b6c5-x2x7q -c checkout --previous --tail 200',
      'oc get secret pricing-credentials -o yaml',
    )
  }
  if (offer.shell) {
    const ping = `http://127.0.0.1:${PORT}/_ping`
    why.push(
      offer.folder
        ? 'where your checkout names the services it calls, and whether pricing answers from your machine'
        : 'which checkouts your machine holds, and whether pricing answers from your machine',
    )
    lines.push(
      offer.folder ? `grep -rnIi --exclude-dir=.git "service" ${offer.folder}/ | head -20` : 'ls',
      `curl -sS --max-time 10 ${ping}`,
      // a call that sends something: the app asks the person for this one whatever is switched on
      `curl -sS --max-time 10 -X POST ${ping}`,
    )
  }
  return { why: why.join('; '), lines }
}

/** Moves a session along its script, based on time. */
function advance(session) {
  const age = Date.now() - session.phaseStart
  const evidence = session.attachment_urls.length
    ? `MANIFEST.md and ${session.attachment_urls.length} attachment(s)`
    : 'the evidence messages'
  if (session.phase === 'new' && age > STEP_MS) {
    session.phase = 'reading'
    session.phaseStart = Date.now()
    say(session, `Reading ${evidence}. Starting with the logs of the crashed run.`)
  } else if (session.phase === 'reading' && age > STEP_MS) {
    // a session whose prompt offers nothing to run goes straight to the question
    session.asked = offered(session.prompt)
    const wanted = request(session.asked)
    session.phase = wanted.lines.length > 0 ? 'request' : 'question'
    session.phaseStart = Date.now()
    if (session.phase === 'request') {
      say(
        session,
        'The previous run of checkout ends with `Connection refused: pricing-service:8080`. I want to see ' +
          `${wanted.why}.\n\n${FENCE}triage-request\n${wanted.lines.join('\n')}\n${FENCE}`,
      )
    } else {
      ask(session)
    }
  } else if (session.phase === 'answered' && age > STEP_MS) {
    session.phase = 'question'
    session.phaseStart = Date.now()
    ask(session)
  } else if (session.phase === 'working' && age > STEP_MS) {
    session.phase = 'finished'
    session.phaseStart = Date.now()
    const pr = 'https://github.example/acme/App-123-checkout-cd/pull/42'
    say(
      session,
      NO_PUSH
        ? 'I cannot push to the deploy repository, so the change is in the patch field of my answer.'
        : 'Opened a pull request that points PRICING_URL at port 8081 for UAT, and rendered the chart to check it.',
    )
    session.pull_requests = NO_PUSH ? [] : [{ pr_url: pr, pr_state: 'open' }]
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
      pull_request_url: NO_PUSH ? '' : pr,
      patch: NO_PUSH ? PATCH : '',
      verification: 'helm template for test/uat/east renders PRICING_URL=http://pricing-service:8081.',
      needs_human: NO_PUSH ? 'Apply the patch to the deploy repository and open the pull request.' : '',
      ...(progress('finished') ? { progress: progress('finished') } : {}),
    }
  }
  // until there is an answer, the structured output says where Devin is
  if (session.phase !== 'finished') session.structured_output = soFar(session.phase)
}

function ask(session) {
  say(
    session,
    'The deploy repository sets `PRICING_URL` to port 8080 for this environment. ' +
      '**Did the pricing service move to another port recently?**',
  )
}

function view(session) {
  advance(session)
  const status = session.terminated ? 'exit' : session.phase === 'new' ? 'new' : 'running'
  const detail = session.terminated
    ? null
    : {
        new: null,
        reading: 'working',
        request: 'waiting_for_user',
        answered: 'working',
        question: 'waiting_for_user',
        working: 'working',
        finished: 'finished',
      }[session.phase]
  return {
    session_id: session.session_id,
    url: `http://127.0.0.1:${PORT}/sessions/${session.session_id}`,
    title: session.title,
    status,
    status_detail: detail,
    tags: session.tags ?? [],
    org_id: session.org_id,
    created_at: session.created_at,
    // Devin's clock for the session moves when the session does, not on every read of it
    updated_at: Math.floor(session.phaseStart / 1000),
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
  if (url.pathname === '/_ping') {
    // what the curl lines of a request call: it answers as the pricing service of the story would
    pings.push({ method: req.method })
    return send(res, 200, { service: 'pricing-service', status: 'UP', port: 8081, method: req.method })
  }
  if (url.pathname === '/_inspect') {
    return send(res, 200, {
      uploads,
      refused,
      refusedMessages,
      pings,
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

  if (GATEWAY && (path === '/attachments' || path.startsWith('/playbooks'))) {
    // the shape a gateway answers with for a path it does not route
    return send(res, 404, { message: 'no Route matched with those values' })
  }
  if (path === '/attachments' && req.method === 'POST') {
    if (!CHUNKED_UPLOADS && !req.headers['content-length']) {
      // a gateway has to know how long a body is before it lets it through: one sent in chunks of
      // unknown total length is turned away whatever its size
      refused.push({ bytes: body.length, why: 'the upload did not say its length' })
      return send(res, 413, { message: 'Request Entity Too Large' })
    }
    if (MAX_UPLOAD_BYTES > 0 && body.length > MAX_UPLOAD_BYTES) {
      refused.push({ bytes: body.length })
      return send(res, 413, { message: 'Request size limit exceeded' })
    }
    const text = body.toString('latin1')
    const name = text.match(/filename="([^"]+)"/)?.[1] ?? 'file'
    const field = text.match(/name="([^"]+)"/)?.[1]
    if (field !== 'file') return send(res, 422, { detail: 'field "file" is required' })
    const attachmentId = id('att')
    writeFileSync(join(DIR, `${attachmentId}-${name}`), body)
    uploads.push({ attachment_id: attachmentId, name, bytes: body.length, said_length: Number(req.headers['content-length'] ?? -1) })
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
      // pages like Devin's: "after" is the cursor of the last item already read
      const first = Math.min(200, Math.max(1, Number(url.searchParams.get('first') ?? 100)))
      const start = url.searchParams.has('after') ? Number(url.searchParams.get('after')) : 0
      if (!Number.isInteger(start) || start < 0) return send(res, 422, { detail: 'invalid cursor' })
      const items = session.messages.slice(start, start + first)
      const more = start + first < session.messages.length
      return send(res, 200, {
        items,
        has_next_page: more,
        end_cursor: more ? String(start + items.length) : null,
        total: session.messages.length,
      })
    }
    if (sessionMatch[2] && req.method === 'POST') {
      const posted = json()
      if (!posted.message) return send(res, 422, { detail: 'message is required' })
      if (messagesToFail > 0) {
        messagesToFail--
        return send(res, 503, { detail: 'upstream unavailable' })
      }
      if (MAX_MESSAGE_CHARS > 0 && posted.message.length >= MAX_MESSAGE_CHARS) {
        // Devin's own words
        refusedMessages.push({ chars: posted.message.length })
        return send(res, 400, { detail: `Message is too long. Must be less than ${MAX_MESSAGE_CHARS} characters.` })
      }
      session.messages.push({
        event_id: id('evt'),
        source: 'user',
        message: posted.message,
        attachment_urls: posted.attachment_urls ?? [],
        created_at: now(),
      })
      if (session.phase === 'request' && !posted.message.startsWith('Evidence part')) {
        // the app answered the request, or said the person declined it
        session.phase = 'answered'
        session.phaseStart = Date.now()
        say(
          session,
          posted.message.includes('decided not to run')
            ? 'Understood, I will work with what I have.'
            : session.asked?.oc
              ? 'Thanks. The service listens on 8081, not 8080. I did not get the secret, and I do not need it.'
              : 'Thanks. Pricing answers on 8081, not 8080.',
        )
      } else if (session.phase === 'question') {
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
