import type { Of, Step } from './runs'

/**
 * What a tool call is and what came back for it, in the words the page uses. The chat and the work
 * pane both read a step through these, so a command or a file reads the same in both.
 */

export const COMMAND_TOOLS = new Set(['run_oc', 'triage_run_command'])
/** The app's own tools for the files in the workspace folder. */
export const FILE_VERBS: Record<string, string> = { read_file: 'Read', edit_file: 'Edit', write_file: 'Write' }
/** How much of a change is shown before it is made. */
const PREVIEW_LINES = 60

// a model does not always keep to the names in the schema; the app understands these too
export const PATH_KEYS = ['path', 'file_path', 'filePath', 'file', 'filename']
const OLD_KEYS = ['old_string', 'oldString', 'old_str', 'old_text', 'old']
const NEW_KEYS = ['new_string', 'newString', 'new_str', 'new_text', 'new']

type Input = Record<string, unknown>

export function word(input: Input, keys: string[]): string | undefined {
  for (const key of keys) {
    const value = input[key]
    if (typeof value === 'string') return value
  }
  return undefined
}

export function numberOf(input: Input, keys: string[]): number | undefined {
  for (const key of keys) {
    const value = Number(input[key])
    if (input[key] != null && Number.isFinite(value)) return value
  }
  return undefined
}

/** The changes an edit_file call asks for, one per place. */
export function changesOf(input: Input): { path?: string; from: string; to: string }[] {
  const path = word(input, PATH_KEYS)
  const changes: { path?: string; from: string; to: string }[] = []
  if (word(input, OLD_KEYS) !== undefined || word(input, NEW_KEYS) !== undefined) {
    changes.push({ path, from: word(input, OLD_KEYS) ?? '', to: word(input, NEW_KEYS) ?? '' })
  }
  for (const key of ['edits', 'replacements', 'changes']) {
    const list = input[key]
    if (!Array.isArray(list)) continue
    for (const entry of list) {
      if (entry && typeof entry === 'object') {
        const fields = entry as Input
        changes.push({ path: word(fields, PATH_KEYS) ?? path, from: word(fields, OLD_KEYS) ?? '', to: word(fields, NEW_KEYS) ?? '' })
      }
    }
  }
  return changes
}

/** Which file, or files, a call to one of the file tools names. */
export function filesOf(call: Of<'tool_call'>): string[] {
  const paths = call.name === 'edit_file' ? changesOf(call.input).map((change) => change.path) : [word(call.input, PATH_KEYS)]
  return [...new Set(paths.filter((path): path is string => !!path))]
}

/** What an edit or a write is about to do, as lines taken out and lines put in. */
export function preview(call: Of<'tool_call'>): string {
  const lines: string[] = []
  if (call.name === 'write_file') {
    for (const line of (word(call.input, ['content', 'contents', 'text']) ?? '').replace(/\n$/, '').split('\n')) lines.push(`+ ${line}`)
  } else {
    const changes = changesOf(call.input)
    const severalFiles = new Set(changes.map((change) => change.path)).size > 1
    for (const change of changes) {
      if (severalFiles && change.path) lines.push(`@@ ${change.path}`)
      else if (lines.length > 0) lines.push('@@')
      if (change.from) for (const line of change.from.replace(/\n$/, '').split('\n')) lines.push(`- ${line}`)
      if (change.to) for (const line of change.to.replace(/\n$/, '').split('\n')) lines.push(`+ ${line}`)
    }
  }
  const more = lines.length - PREVIEW_LINES
  return more > 0 ? [...lines.slice(0, PREVIEW_LINES), `… ${more} more ${more === 1 ? 'line' : 'lines'}`].join('\n') : lines.join('\n')
}

/** The command line for the tools that run one; the tool name for anything else. */
export function describeCall(call: Of<'tool_call'>): { command: boolean; text: string } {
  if (call.name === 'triage_run_command' && typeof call.input.command === 'string') {
    return { command: true, text: call.input.command }
  }
  const args = call.input.args ?? call.input.command
  if (call.name === 'run_oc' && (Array.isArray(args) || typeof args === 'string')) {
    const words = Array.isArray(args) ? args.map(String) : [args]
    const line = words.map((word) => (/[\s'"]/.test(word) && Array.isArray(args) ? `'${word}'` : word)).join(' ')
    return { command: true, text: /^(oc|kubectl)\b/.test(line) ? line : `oc ${line}` }
  }
  if (call.name === 'use_repo') {
    const repo = call.input.repo ?? call.input.url ?? call.input.name
    const branch = typeof call.input.branch === 'string' && call.input.branch ? `, branch ${call.input.branch}` : ''
    if (typeof repo === 'string') return { command: false, text: `use_repo ${repo}${branch}${call.input.update === true ? ', update' : ''}` }
  }
  return { command: false, text: call.name }
}

/** How read_file starts what it gives back: "src/App.tsx, lines 1-40 of 212". */
export const READ_HEAD = /^[^\n]*, (lines? \d+(?:-\d+)? of \d+)[^\n]*\n/

/** Command tools repeat the command on the first line of their output; the header already shows it. */
export function body(step: Step): string {
  const output = (step.result?.output ?? '').trim()
  if (COMMAND_TOOLS.has(step.call.name)) return output.replace(/^\$ .*\n?/, '').trim()
  // a file that was read names itself on its first line; the header already does
  if (step.call.name === 'read_file' && step.result?.outcome !== 'failed') return (step.result?.output ?? '').replace(READ_HEAD, '').replace(/\n+$/, '')
  return output
}

/** Which lines of the file came back, when read_file said so. */
export function linesRead(step: Step): string | undefined {
  return step.call.name === 'read_file' ? READ_HEAD.exec(step.result?.output ?? '')?.[1] : undefined
}

/** How an outcome is said next to a step, when it needs saying. */
export const OUTCOME_LABEL = { ok: '', failed: 'failed', blocked: 'blocked', denied: 'denied' } as const

/**
 * What is shown under a step once it is over: what it printed, or in words why it did not run.
 */
export function shownOutput(step: Step): string {
  const outcome = step.result?.outcome ?? 'ok'
  const output = body(step)
  if (outcome === 'denied') return step.settled?.by === 'timeout' ? 'Not run: nobody answered the approval request in time.' : 'Not run: you denied it.'
  if (outcome === 'blocked') return output.replace(/^BLOCKED:\s*/, '')
  return output || '(no output)'
}
