/**
 * What the stand-in for a model does with a prompt: which tools it calls, and what it answers.
 * The fake bridge's own model and the fake Claude Code both follow it, so the app can be tested
 * the same way whichever agent is chosen.
 */
import { RUN_COMMAND_TOOL } from '../toolHost'

export const FAKE_READ_FILE = 'copilot_readFile'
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

export interface ScriptedAnswer {
  answer: string
  toolRounds: number
}

/**
 * @param who  how the stand-in names itself in its answer
 * @param call runs one tool the way this stand-in's agent would, and resolves with its output
 */
export async function scriptedRun(
  who: string,
  prompt: string,
  toolNames: string[],
  call: (name: string, input: Record<string, unknown>) => Promise<string>,
): Promise<ScriptedAnswer> {
  let toolRounds = 0
  let evidence = ''
  const ask = userRequest(prompt)
  const offered = new Set(toolNames)
  const has = (name: string) => offered.has(name)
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
  const first = toolNames[0]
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
