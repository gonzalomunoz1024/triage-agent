import type { ChangedFile, ChangeStatus, RepoChanges, WorkspaceChanges } from '../types/changes'
import type { Session, WorkspaceStatus } from '../types/triage'
import { isLive, timeline, type Step } from './runs'
import { body, changesOf, COMMAND_TOOLS, describeCall, filesOf, PATH_KEYS, word } from './steps'

/**
 * What the work pane shows beside a session, worked out from what the session already holds: the
 * commands the agent ran, the files it opened, and which repositories to ask git about.
 */

/** Where a call stands: still going, waiting for the person, or how it ended. */
export type StepState = 'running' | 'waiting' | 'stopped' | 'ok' | 'failed' | 'blocked' | 'denied'

function stateOf(step: Step, live: boolean): StepState {
  if (step.result) return step.result.outcome ?? 'ok'
  if (!live) return 'stopped'
  return step.asked && !step.settled ? 'waiting' : 'running'
}

type Seen = Array<{ step: Step; state: StepState }>

/** Every tool call of a session with what happened to it, oldest first. */
function stepsOf(session: Session): Seen {
  return session.runs.flatMap((run) => {
    const live = isLive(run)
    return timeline(run).flatMap((item) => (item.kind === 'step' ? [{ step: item.step, state: stateOf(item.step, live) }] : []))
  })
}

/** One command the agent ran, or asked to run. */
export interface CommandEntry {
  key: string
  step: Step
  /** the command line, as the chat shows it */
  text: string
  /** where it ran, or why the agent ran it, when it said so */
  details?: string
  state: StepState
}

/** The commands of a session, oldest first, the way a terminal keeps them. */
export function commandsOf(session: Session, seen: Seen = stepsOf(session)): CommandEntry[] {
  return seen.flatMap(({ step, state }) => {
    if (!COMMAND_TOOLS.has(step.call.name)) return []
    const said = describeCall(step.call)
    if (!said.command) return []
    const details = step.call.input.cwd ?? step.call.input.explanation
    return [{ key: step.call.callId, step, text: said.text, details: typeof details === 'string' && details ? details : undefined, state }]
  })
}

/** VS Code's own tool for reading a file, which a model may be offered beside the app's. */
const VSCODE_READ = 'copilot_readFile'
const READS = new Set(['read_file', VSCODE_READ])
const EDITS = new Set(['edit_file'])
const WRITES = new Set(['write_file'])

/** One file the agent opened in a session, and what it did with it. */
export interface FileEntry {
  /** as the agent named it: from the workspace folder down */
  path: string
  reads: number
  edits: number
  writes: number
  /** calls that named it and did not go through */
  refusals: number
  /** the last time it was read, with what came back */
  lastRead?: Step
  /** the last change that went through */
  lastChange?: Step
  /** the last call that did not go through, for a file nothing else happened to */
  lastRefusal?: Step
  /** something is being done to it right now */
  busy: boolean
  /** where in the session it was last touched; larger is later */
  at: number
  /** where it was last read, and last changed, on the same scale */
  readAt: number
  changedAt: number
}

/** A path as one name for one file: no `./` in front, and from the workspace folder down when that is known. */
function tidy(path: string, workspace?: string): string {
  let tidied = path.trim().replace(/\\/g, '/')
  if (workspace && tidied.startsWith(`${workspace.replace(/\/+$/, '')}/`)) tidied = tidied.slice(workspace.replace(/\/+$/, '').length + 1)
  return tidied.replace(/^(\.\/)+/, '')
}

/** The files of a session, the one touched last first. */
export function filesTouched(session: Session, workspace?: string, seen: Seen = stepsOf(session)): FileEntry[] {
  const byPath = new Map<string, FileEntry>()
  seen.forEach(({ step, state }, index) => {
    const name = step.call.name
    const kind = READS.has(name) ? 'read' : EDITS.has(name) ? 'edit' : WRITES.has(name) ? 'write' : null
    if (!kind) return
    const named = name === VSCODE_READ ? [word(step.call.input, PATH_KEYS)].filter((path): path is string => !!path) : filesOf(step.call)
    for (const raw of named) {
      const path = tidy(raw, workspace)
      if (!path) continue
      let entry = byPath.get(path)
      if (!entry) byPath.set(path, (entry = { path, reads: 0, edits: 0, writes: 0, refusals: 0, busy: false, at: index, readAt: -1, changedAt: -1 }))
      entry.at = index
      if (state === 'running' || state === 'waiting') {
        entry.busy = true
      } else if (state === 'ok') {
        if (kind === 'read') {
          entry.reads += 1
          entry.lastRead = step
          entry.readAt = index
        } else {
          if (kind === 'edit') entry.edits += 1
          else entry.writes += 1
          entry.lastChange = step
          entry.changedAt = index
        }
      } else {
        entry.refusals += 1
        entry.lastRefusal = step
      }
    }
  })
  return [...byPath.values()].sort((a, b) => b.at - a.at)
}

/** "once", "twice", "3 times". */
export function times(count: number): string {
  return count === 1 ? 'once' : count === 2 ? 'twice' : `${count} times`
}

/** What happened to a file, in a few words: "Read twice", "Written, edited once". */
export function fileSummary(entry: FileEntry): string {
  const parts: string[] = []
  if (entry.writes > 0) parts.push(entry.writes === 1 ? 'written' : `written ${times(entry.writes)}`)
  if (entry.edits > 0) parts.push(`edited ${times(entry.edits)}`)
  if (entry.reads > 0) parts.push(`read ${times(entry.reads)}`)
  if (parts.length === 0) parts.push(entry.busy ? 'being opened' : 'not opened')
  const said = parts.join(', ')
  return said[0].toUpperCase() + said.slice(1)
}

/** What the agent was given of a file the last time it read it, without the line that names the file. */
export function readText(step: Step): string {
  return step.call.name === VSCODE_READ ? (step.result?.output ?? '').replace(/\n+$/, '') : body(step)
}

/**
 * The repositories whose changes a session is about: the ones picked for it, and any other
 * repository of the workspace the agent changed a file in.
 */
export function changeRepos(session: Session, workspace: WorkspaceStatus | null, seen: Seen = stepsOf(session)): string[] {
  const names = (session.picks?.repos ?? []).map((repo) => repo.name)
  const known = new Set((workspace?.repos ?? []).map((repo) => repo.name))
  for (const { step } of seen) {
    if (!EDITS.has(step.call.name) && !WRITES.has(step.call.name)) continue
    const paths = EDITS.has(step.call.name) ? changesOf(step.call.input).map((change) => change.path) : [word(step.call.input, PATH_KEYS)]
    for (const path of paths) {
      const first = path ? tidy(path, workspace?.directory).split('/')[0] : ''
      if (first && known.has(first) && !names.includes(first)) names.push(first)
    }
  }
  return [...new Set(names.filter(Boolean))]
}

/**
 * Changes as often as something happened that may have changed a file: a tool gave its result, or
 * an answer ended. The pane asks git again when it does.
 */
export function workDone(session: Session): number {
  let count = 0
  for (const run of session.runs) {
    if (!isLive(run)) count += 1
    for (const event of run.events) if (event.type === 'tool_result') count += 1
  }
  return count
}

/** Everything the pane works out from a session, read from it in one pass. */
export interface SessionWork {
  commands: CommandEntry[]
  files: FileEntry[]
  /** the repositories to ask git about */
  repos: string[]
  /** see {@link workDone} */
  done: number
}

export function sessionWork(session: Session, workspace: WorkspaceStatus | null): SessionWork {
  const seen = stepsOf(session)
  return {
    commands: commandsOf(session, seen),
    files: filesTouched(session, workspace?.directory, seen),
    repos: changeRepos(session, workspace, seen),
    done: workDone(session),
  }
}

const STATUSES = new Set<ChangeStatus>(['modified', 'added', 'deleted', 'renamed', 'untracked', 'conflicted'])
const count = (value: unknown): number | null => (typeof value === 'number' && Number.isFinite(value) ? value : null)
const text = (value: unknown): string | null => (typeof value === 'string' && value ? value : null)

/**
 * The app's answer with every list and field the page reads in place. The server leaves out what
 * is empty, and a page that trusts a list to be there goes white when it is not.
 */
export function wholeChanges(raw: unknown): WorkspaceChanges {
  const repos = Array.isArray((raw as { repos?: unknown } | null)?.repos) ? ((raw as { repos: unknown[] }).repos as unknown[]) : []
  return {
    repos: repos.flatMap((entry): RepoChanges[] => {
      if (!entry || typeof entry !== 'object') return []
      const given = entry as Record<string, unknown>
      const name = text(given.name)
      if (!name) return []
      const files = (Array.isArray(given.files) ? given.files : []).flatMap((one): ChangedFile[] => {
        if (!one || typeof one !== 'object') return []
        const file = one as Record<string, unknown>
        const path = text(file.path)
        if (!path) return []
        return [
          {
            path,
            from: text(file.from),
            status: STATUSES.has(file.status as ChangeStatus) ? (file.status as ChangeStatus) : 'modified',
            additions: count(file.additions),
            deletions: count(file.deletions),
            binary: file.binary === true,
            diff: typeof file.diff === 'string' ? file.diff : null,
            truncated: file.truncated === true,
          },
        ]
      })
      const sum = (key: 'additions' | 'deletions') => files.reduce((total, file) => total + (file[key] ?? 0), 0)
      return [
        {
          name,
          branch: text(given.branch),
          commit: text(given.commit),
          upstream: text(given.upstream),
          ahead: count(given.ahead),
          // an app that does not say yet still knows how far ahead of its upstream a branch is
          unpushed: Math.max(0, count(given.unpushed) ?? count(given.ahead) ?? 0),
          ownBranch: given.ownBranch === true,
          files,
          additions: count(given.additions) ?? sum('additions'),
          deletions: count(given.deletions) ?? sum('deletions'),
          truncated: given.truncated === true,
          problem: text(given.problem),
        },
      ]
    }),
  }
}

/** How many files are changed in all of them. */
export const changedFiles = (changes: WorkspaceChanges | null): number => (changes?.repos ?? []).reduce((total, repo) => total + repo.files.length, 0)

/** "a", "a and b", "a, b and c". */
export function listed(names: string[]): string {
  if (names.length <= 1) return names[0] ?? ''
  return `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`
}

/** The word for what happened to a changed file. */
export const STATUS_WORD: Record<ChangeStatus, string> = {
  modified: 'Modified',
  added: 'Added',
  deleted: 'Deleted',
  renamed: 'Renamed',
  untracked: 'New',
  conflicted: 'Conflict',
}
