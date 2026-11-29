/**
 * What the stand-in for a model does with a prompt: which tools it calls, and what it answers.
 * The fake bridge's own model and the fake Claude Code both follow it, so the app can be tested
 * the same way whichever agent is chosen.
 */
import type { HistoryMessage } from '../protocol'
import { RUN_COMMAND_TOOL } from '../toolHost'

export const FAKE_READ_FILE = 'copilot_readFile'
/** One of Copilot's own tools for changing files. It only works inside VS Code's chat view. */
export const FAKE_CHAT_ONLY_EDIT = 'copilot_multiReplaceString'
const READ_FILE = 'read_file'
const EDIT_FILE = 'edit_file'
const WRITE_FILE = 'write_file'
/** The file the scripted edit works on, in a folder of its own in the workspace. */
const NOTES = 'triage-agent-fake/notes.md'
const LIST_REPOS = 'list_repos'
const USE_REPO = 'use_repo'
const ASK_USER = 'ask_user'
const REPORT_FINDINGS = 'report_findings'
const UPDATE_PLAN = 'update_plan'
/** The steps of the scripted investigation, as the stand-in shows them to the person. */
const PLAN = ['List the pods', "Read the failing pod's log", 'Report the cause']
/** The plan with its first `done` steps finished and the next one in progress. */
const planAt = (done: number) => ({
  steps: PLAN.map((step, index) => ({ step, status: index < done ? 'done' : index === done ? 'in_progress' : 'pending' })),
})
/** The app puts this line between its own guidance and what the person typed. */
const REQUEST_MARKER = "The user's request:"

/** How the app closes each skill it writes out in front of what the person typed. */
const SKILL_END = '</skill>'
/**
 * What comes after what the person typed when the message has pictures: the app's note that names
 * them, and the lines the bridge adds for the ones a model could not be shown.
 */
const AFTER_THE_WORDS = /\n\n\[(?:Attached pictures\]|The picture .+ could not be shown to you: )/

/** What follows the app's guidance: the skills attached to the message, then what the person typed. */
function afterGuidance(prompt: string): string {
  const at = prompt.lastIndexOf(REQUEST_MARKER)
  return at < 0 ? prompt : prompt.slice(at + REQUEST_MARKER.length)
}

/** What the person typed, without the app's guidance and attached skills before it or the answer contract after it. */
function userRequest(prompt: string): string {
  const said = afterGuidance(prompt)
  const skills = said.lastIndexOf(SKILL_END)
  const ask = skills < 0 ? said : said.slice(skills + SKILL_END.length)
  const contract = ask.indexOf('\n\nReply with a single JSON object')
  const words = contract < 0 ? ask : ask.slice(0, contract)
  const pictures = AFTER_THE_WORDS.exec(words)
  return (pictures ? words.slice(0, pictures.index) : words).trim()
}

// ── pictures: the stand-in says what reached it, so a test can tell ─────────────

/** A picture the model was not shown, and why. */
export interface NotShown {
  name: string
  reason: string
}

/**
 * What the stand-in says first about the pictures of a message.
 *
 * @param shown    the kind of each picture the model was really handed, for example `image/png`
 * @param notShown the pictures that came with the message and did not reach the model
 * @param earlier  how many pictures of earlier messages the model was handed again
 */
export function pictureReport(shown: string[], notShown: NotShown[], earlier = 0): string {
  const said: string[] = []
  if (shown.length > 0) said.push(`I was shown ${shown.length} ${shown.length === 1 ? 'picture' : 'pictures'}: ${shown.join(', ')}.`)
  for (const picture of notShown) said.push(`I could not be shown ${picture.name}: ${picture.reason}.`)
  if (earlier > 0) said.push(`Earlier pictures still shown to me: ${earlier}.`)
  return said.join(' ')
}

/** The answer with that report in front of it. The one-word reply and the JSON answer are read whole by the app, so they stay as they are. */
export function withPictureReport(answer: string, report: string): string {
  return !report || answer === 'DONE' || answer.startsWith('{') ? answer : `${report} ${answer}`
}

/** The pictures the bridge said it could not hand over, read back from the lines it added to the prompt. */
export function notShownIn(prompt: string): NotShown[] {
  return [...prompt.matchAll(/^\[The picture (.+?) could not be shown to you: (.+)\.\]$/gm)].map((match) => ({ name: match[1], reason: match[2] }))
}

/**
 * What the app told the model was picked in the prompt box: the session's repositories and
 * clusters from its guidance, and the skills attached to this message.
 */
function picked(prompt: string, history: HistoryMessage[]): string {
  const guidance = [...history.map((message) => message.text ?? ''), prompt].join('\n')
  /** The "- " lines under the last place the app wrote this heading. */
  const under = (heading: string): string[] => {
    const at = guidance.lastIndexOf(heading)
    if (at < 0) return []
    const items: string[] = []
    for (const line of guidance.slice(at).split('\n').slice(1)) {
      if (line.startsWith('- ')) items.push(line)
      else if (items.length > 0) break
    }
    return items
  }
  const repos = under('The user picked these repositories for this session.').map((line) => {
    const name = /^- (\S+): folder/.exec(line)?.[1] ?? line
    const branch = /, branch ([^,\s]+)/.exec(line)?.[1]
    return branch ? `${name} on ${branch}` : name
  })
  const clusters = under('The user picked these clusters for this session.').map((line) => /^- --context (\S+)/.exec(line)?.[1] ?? line)
  const skills = [...afterGuidance(prompt).matchAll(/<skill name="([^"]*)">/g)].map((match) => match[1])
  const list = (items: string[]) => (items.length > 0 ? items.join(', ') : 'none')
  return `Repositories: ${list(repos)}. Clusters: ${list(clusters)}. Skills: ${list(skills)}.`
}

/** How the app's own messages to a model that stopped early begin. A person never types these. */
const NUDGE = /^(You stopped before finishing|Finish now)\b/

/**
 * What the person asked earlier in the session, oldest first: from the history an agent is handed,
 * or from a session the app wrote out as text for an agent that takes only one.
 */
function earlierRequests(prompt: string, history: HistoryMessage[]): string[] {
  if (history.length > 0) {
    return history
      .filter((message) => message.role === 'user' && !message.results?.length && message.text)
      .map((message) => userRequest(message.text ?? ''))
      .filter((ask) => !NUDGE.test(ask))
  }
  const written = prompt.slice(0, Math.max(0, prompt.lastIndexOf(REQUEST_MARKER)))
  return [...written.matchAll(/\[The user said\]\n([\s\S]*?)(?=\n\n\[|$)/g)].map((match) => match[1].trim())
}

export interface ScriptedAnswer {
  answer: string
  toolRounds: number
}

/**
 * @param who     how the stand-in names itself in its answer
 * @param call    runs one tool the way this stand-in's agent would, and resolves with its output
 * @param history what was said in the session before this prompt, for an agent that is handed it
 */
export async function scriptedRun(
  who: string,
  prompt: string,
  toolNames: string[],
  call: (name: string, input: Record<string, unknown>) => Promise<string>,
  history: HistoryMessage[] = [],
): Promise<ScriptedAnswer> {
  let toolRounds = 0
  let evidence = ''
  const ask = userRequest(prompt)
  const offered = new Set(toolNames)
  const has = (name: string) => offered.has(name)
  const earlier = earlierRequests(prompt, history)

  // ── a session: what a model does with what was said before ──
  if (NUDGE.test(ask)) {
    // The app says the last reply was not an answer. After a scripted investigation the stand-in
    // carries on and reports; anything else it had answered in full, which it says with one word.
    const investigating = /\binvestigate\b/i.test(earlier.at(-1) ?? '') && has(REPORT_FINDINGS)
    if (!investigating) return { answer: 'DONE', toolRounds: 0 }
    if (has('run_oc')) await call('run_oc', { args: ['logs', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo', '--tail', '50'] })
    // every step ticked off before the report, as the app asks a model to
    if (has(UPDATE_PLAN)) await call(UPDATE_PLAN, planAt(PLAN.length))
    await call(REPORT_FINDINGS, {
      summary: 'Checkout crashes on start because it cannot reach the pricing service.',
      rootCause: 'The pricing URL names pricing-service:8080, and nothing answers there from the demo project.',
      locations: [{ file: 'checkout/src/main/resources/application.yml', line: 14, note: 'pricing.url points at pricing-service:8080' }],
      evidence: ['ERROR java.net.ConnectException: Connection refused: pricing-service:8080', 'checkout-7d9f8b6c5-x2x7q    0/1     CrashLoopBackOff'],
      fix: 'Point pricing.url at the pricing service of this project, then redeploy.',
      confidence: 82,
      notChecked: ['Whether the pricing service itself is up in another project.'],
    })
    return { answer: `This is ${who}. The report has the cause; fix the pricing URL and redeploy.`, toolRounds: 2 }
  }
  if (/\bwhat (was|is) picked\b/i.test(ask)) {
    return { answer: `This is ${who}. ${picked(prompt, history)}`, toolRounds: 0 }
  }
  if (/\bwhat did i (ask|say)\b/i.test(ask)) {
    const answer = earlier.length
      ? `This is ${who}. Before this you asked: ${earlier.map((said) => `"${said.slice(0, 80)}"`).join(', then ')}.`
      : `This is ${who}. This is the first thing you asked in this session.`
    return { answer, toolRounds: 0 }
  }
  if (/\bask me\b/i.test(ask) && has(ASK_USER)) {
    const said = await call(ASK_USER, {
      question: 'Which environment is this in?',
      options: ['dev', 'prod'],
      why: 'The two are on different clusters.',
    })
    return { answer: `This is ${who}. Your answer reached me as: ${said}`, toolRounds: 1 }
  }
  if (/\bout of memory\b/i.test(ask) && has(REPORT_FINDINGS)) {
    // A problem in a cluster alone: there is no file to point at, and this report lists nothing.
    // A real model's report looks like this whenever no repository is involved.
    if (has('run_oc')) await call('run_oc', { args: ['get', 'pods', '-n', 'demo'] })
    await call(REPORT_FINDINGS, {
      summary: 'The pod restarts because it runs out of memory.',
      rootCause: 'Its memory limit is lower than what the JVM asks for at start.',
      confidence: 90,
    })
    return { answer: `This is ${who}. The pod is out of memory; the report says why.`, toolRounds: 2 }
  }
  const fixIn = /\bfix\b[^.]*?\bin\s+([\w.-]+)/i.exec(ask)?.[1]?.replace(/\.+$/, '')
  if (fixIn && has(EDIT_FILE) && has(WRITE_FILE)) {
    // a fix in a repository of the workspace, the way a model makes one: read the file, change it,
    // add the file that was missing, then look at what git says is different now
    const readme = `${fixIn}/README.md`
    const before = has(READ_FILE) ? await call(READ_FILE, { path: readme }) : ''
    const title = /^\s*1\t(.*)$/m.exec(before)?.[1] ?? ''
    let rounds = has(READ_FILE) ? 1 : 0
    if (title) {
      await call(EDIT_FILE, { path: readme, old_string: title, new_string: `${title}\n\nPricing is reached on port 8081.` })
      rounds += 1
    }
    await call(WRITE_FILE, { path: `${fixIn}/config/application.yml`, content: 'pricing:\n  url: http://pricing-service:8081\n' })
    rounds += 1
    if (has(RUN_COMMAND_TOOL)) {
      await call(RUN_COMMAND_TOOL, { command: 'git status --short', cwd: fixIn })
      rounds += 1
    }
    return { answer: `This is ${who}. I pointed ${fixIn} at port 8081: one line in README.md and a new config/application.yml. Nothing is committed.`, toolRounds: rounds }
  }
  if (/\bedit a file\b/i.test(ask) && has(EDIT_FILE)) {
    // the app's own file tools: write a file, change one line of it, read it back
    const outputs: string[] = []
    // a model that is offered Copilot's own editor reaches for it first
    if (has(FAKE_CHAT_ONLY_EDIT)) outputs.push(await call(FAKE_CHAT_ONLY_EDIT, { replacements: [] }))
    if (has(WRITE_FILE)) outputs.push(await call(WRITE_FILE, { path: NOTES, content: '# Notes\n\nfirst line\nsecond line\n' }))
    outputs.push(await call(EDIT_FILE, { path: NOTES, old_string: 'second line', new_string: 'second line, changed' }))
    if (has(READ_FILE)) outputs.push(await call(READ_FILE, { path: NOTES }))
    if (/\boutside\b/i.test(ask)) outputs.push(await call(WRITE_FILE, { path: '../outside-the-workspace.txt', content: 'x\n' }))
    return { answer: `This is ${who}. ${outputs.at(-1) ?? ''}`, toolRounds: outputs.length }
  }
  if (/\binvestigate\b/i.test(ask) && has(REPORT_FINDINGS)) {
    // shows its plan, looks once, then stops on a remark, the way a model that needs pushing on does
    if (has(UPDATE_PLAN)) await call(UPDATE_PLAN, planAt(0))
    if (has('run_oc')) await call('run_oc', { args: ['get', 'pods', '-n', 'demo'] })
    else if (has(LIST_REPOS)) await call(LIST_REPOS, {})
    return { answer: 'One pod is crash-looping. I will look at its log next.', toolRounds: 1 }
  }
  // With one kind of tool on offer the fake uses it, whatever was asked. With every tool on offer
  // (the app's default) it goes by the person's words, as a model would.
  const kinds = [has('run_oc'), has(RUN_COMMAND_TOOL), has(USE_REPO) || has(LIST_REPOS)].filter(Boolean).length
  const several = kinds > 1
  const wantsOc = has('run_oc') && (!several || /\b(pods?|openshift|cluster)\b/i.test(ask))
  const wantsRepo = (has(USE_REPO) || has(LIST_REPOS)) && (!several || /\brepositor(y|ies)\b/i.test(ask))
  const wantsCommand = has(RUN_COMMAND_TOOL) && (!several || /\b(look around|marker file)\b/i.test(ask))

  const use = async (name: string, input: Record<string, unknown>): Promise<string> => {
    toolRounds += 1
    const output = await call(name, input)
    evidence += output + '\n'
    return output
  }

  if (wantsOc) {
    // a scripted investigation: list pods, read a log, and (when asked to) try something forbidden
    await use('run_oc', { args: ['get', 'pods', '-n', 'demo'] })
    await use('run_oc', { args: ['logs', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo', '--tail', '50'] })
    if (/\b(delete|restart)\b/i.test(ask)) await use('run_oc', { args: ['delete', 'pod', 'checkout-7d9f8b6c5-x2x7q', '-n', 'demo'] })
  }
  if (wantsRepo) {
    // see what is in the workspace, get the repository that was named, then look inside it
    if (has(LIST_REPOS)) await use(LIST_REPOS, {})
    const named = /\b(?:clone|use|open)\s+(\S+)/i.exec(ask)?.[1]?.replace(/[.,;:!?)]+$/, '')
    if (named && has(USE_REPO)) {
      const branch = /\bbranch\s+(\S+)/i.exec(ask)?.[1]?.replace(/[.,;:!?)]+$/, '')
      const result = await use(USE_REPO, { repo: named, ...(branch ? { branch } : {}), ...(/\bupdate\b/i.test(ask) ? { update: true } : {}) })
      const folder = /^Repository (\S+) /.exec(result)?.[1]
      // a folder name, not a full path: the app resolves it against the workspace folder
      if (folder && has(RUN_COMMAND_TOOL)) await use(RUN_COMMAND_TOOL, { command: 'git log --oneline -1', cwd: folder })
    }
  }
  if (wantsCommand) {
    // VS Code's tools: read a file, run a harmless command, and (when asked to) one that deletes
    if (has(FAKE_READ_FILE)) await use(FAKE_READ_FILE, { filePath: 'README.md' })
    await use(RUN_COMMAND_TOOL, { command: 'echo triage-bridge-ok' })
    if (/\bmarker file\b/i.test(ask)) await use(RUN_COMMAND_TOOL, { command: 'rm -f triage-agent-fake-marker.tmp' })
  }
  // the session's own tools are for a plan, a question or a report, not for gathering evidence
  const first = toolNames.find((name) => name !== ASK_USER && name !== REPORT_FINDINGS && name !== UPDATE_PLAN)
  if (toolRounds === 0 && first && kinds === 0) {
    // some other single tool, such as the sample log tool
    await use(first, { namespace: 'demo', pod: 'checkout-7d9f8b6c5-x2x7q', tailLines: 50 })
  }

  const firstLogLine = evidence.split('\n').find((line) => /error|exception/i.test(line) && !line.startsWith('$'))
  const diagnosis = firstLogLine
    ? `The pod log shows: ${firstLogLine.trim()}`
    : toolRounds > 0
      ? `The tools returned: ${evidence.trim().split('\n').filter((line) => !line.startsWith('$')).slice(0, 6).join(' | ')}`
      : `Fake diagnosis: nothing was analysed because this is ${who}.`
  const answer = /"diagnosis"/.test(prompt)
    ? JSON.stringify({ diagnosis, confidence: firstLogLine ? 72 : 10 })
    : `This is ${who} answering "${ask.slice(0, 60)}". ${diagnosis}`
  return { answer, toolRounds }
}

/** The answer in the pieces a model would stream it in. */
export function pieces(answer: string): string[] {
  return answer.split(/(?<=\s)/)
}
