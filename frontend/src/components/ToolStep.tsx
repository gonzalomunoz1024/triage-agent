import { cx } from '../lib/cx'
import type { Of, Step } from '../lib/runs'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'
import { StatusDot } from './ui/StatusDot'

const COMMAND_TOOLS = new Set(['run_oc', 'triage_run_command'])
/** The app's own tools for the files in the workspace folder. */
const FILE_VERBS: Record<string, string> = { read_file: 'Read', edit_file: 'Edit', write_file: 'Write' }
/** How much of a change is shown before it is made. */
const PREVIEW_LINES = 60

// a model does not always keep to the names in the schema; the app understands these too
const PATH_KEYS = ['path', 'file_path', 'filePath', 'file', 'filename']
const OLD_KEYS = ['old_string', 'oldString', 'old_str', 'old_text', 'old']
const NEW_KEYS = ['new_string', 'newString', 'new_str', 'new_text', 'new']

type Input = Record<string, unknown>

function word(input: Input, keys: string[]): string | undefined {
  for (const key of keys) {
    const value = input[key]
    if (typeof value === 'string') return value
  }
  return undefined
}

function numberOf(input: Input, keys: string[]): number | undefined {
  for (const key of keys) {
    const value = Number(input[key])
    if (input[key] != null && Number.isFinite(value)) return value
  }
  return undefined
}

/** The changes an edit_file call asks for, one per place. */
function changesOf(input: Input): { path?: string; from: string; to: string }[] {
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
function filesOf(call: Of<'tool_call'>): string[] {
  const paths = call.name === 'edit_file' ? changesOf(call.input).map((change) => change.path) : [word(call.input, PATH_KEYS)]
  return [...new Set(paths.filter((path): path is string => !!path))]
}

/** What an edit or a write is about to do, as lines taken out and lines put in. */
function preview(call: Of<'tool_call'>): string {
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

/** Lines taken out in red and lines put in in green, the way a diff is read. */
function DiffLines({ text }: { text: string }) {
  return (
    <pre className="mt-1.5 max-h-64 overflow-auto rounded-sm font-mono text-caption2 text-secondary">
      {text.split('\n').map((line, index) => (
        <span
          key={index}
          className={cx(
            'block min-w-max whitespace-pre px-1.5',
            line.startsWith('+ ') || line === '+' ? 'bg-healthy-tint text-primary' : '',
            line.startsWith('- ') || line === '-' ? 'bg-critical-tint text-primary' : '',
            line.startsWith('@@') || line.startsWith('…') ? 'text-tertiary' : '',
          )}
        >
          {line || ' '}
        </span>
      ))}
    </pre>
  )
}

/** The command line for the tools that run one; the tool name for anything else. */
function describeCall(call: Of<'tool_call'>): { command: boolean; text: string } {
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

/** Command tools repeat the command on the first line of their output; the header already shows it. */
function body(step: Step): string {
  const output = (step.result?.output ?? '').trim()
  return COMMAND_TOOLS.has(step.call.name) ? output.replace(/^\$ .*\n?/, '').trim() : output
}

const OUTCOME_LABEL = { ok: '', failed: 'failed', blocked: 'blocked', denied: 'denied' } as const

/** A small grey note on how a call came to run. */
function approvalNote(step: Step): string {
  if (!step.settled?.approved) return step.settled?.by === 'timeout' ? 'no answer' : ''
  return step.settled.by === 'auto_run' ? 'auto-run' : 'approved'
}

interface Props {
  step: Step
  /** who called it, as the page names them */
  actor: string
  /** the run it belongs to is still going */
  live: boolean
  /** the run was sent with auto-run on */
  autoRun: boolean
  onDecide: (callId: string, approve: boolean) => void
}

/** One tool call: what was asked for, whether it waits for the person, and what came back. */
export function ToolStep({ step, actor, live, autoRun, onDecide }: Props) {
  const { command, text } = describeCall(step.call)
  const outcome = step.result?.outcome ?? 'ok'
  const refused = outcome === 'blocked' || outcome === 'denied'
  const waiting = live && !!step.asked && !step.settled && !step.result
  const output = body(step)
  const note = approvalNote(step)
  const details = step.call.input.cwd ?? step.call.input.explanation
  const verb = FILE_VERBS[step.call.name]
  const files = verb ? filesOf(step.call) : []
  const changes = verb && verb !== 'Read'
  const from = numberOf(step.call.input, ['start_line', 'startLine', 'offset', 'from'])
  const to = numberOf(step.call.input, ['end_line', 'endLine', 'to'])
  // what a change will do is shown until what it did comes back
  const planned = changes && !step.result ? preview(step.call) : ''
  return (
    <div className={cx('rounded-md px-3 py-2', refused || waiting ? 'bg-warning-tint' : 'bg-surface-secondary')}>
      <div className="flex items-start gap-2 text-caption font-medium text-secondary">
        <Icon
          name={refused || waiting ? 'warning' : changes ? 'compose' : 'wrench'}
          size={13}
          className={cx('mt-0.5 shrink-0', (refused || waiting) && 'text-warning')}
        />
        {command ? (
          <code className="min-w-0 flex-1 whitespace-pre-wrap break-all font-mono text-caption text-primary">{text}</code>
        ) : verb ? (
          <span className="min-w-0 flex-1">
            {verb}{' '}
            <code className="break-all font-mono text-caption font-normal text-primary">{files.length > 0 ? files.join(', ') : 'a file'}</code>
            {verb === 'Read' && from !== undefined && (
              <span className="font-normal text-tertiary">
                {' '}
                from line {from}
                {to !== undefined ? ` to ${to}` : ''}
              </span>
            )}
          </span>
        ) : (
          <span className="min-w-0 flex-1">
            {actor} called {text}
            <span className="mt-0.5 block max-h-40 overflow-y-auto break-all font-mono text-caption2 font-normal">{JSON.stringify(step.call.input)}</span>
          </span>
        )}
        {!step.result && live && !waiting && <StatusDot kind="muted" pulse className="mt-1" />}
        {note && <span className="shrink-0 text-caption2 font-normal text-tertiary">{note}</span>}
        {step.result && OUTCOME_LABEL[outcome] && (
          <span className={cx('shrink-0 rounded-full px-2 py-0.5 text-caption2', refused ? 'bg-surface text-warning' : 'bg-critical-tint text-critical')}>
            {OUTCOME_LABEL[outcome]}
          </span>
        )}
      </div>
      {command && typeof details === 'string' && details && <div className="mt-1 pl-[21px] text-caption2 text-tertiary">{details}</div>}
      {planned && <DiffLines text={planned} />}
      {waiting && (
        <div className="mt-2 flex flex-wrap items-center gap-2 pl-[21px]">
          <span className="mr-auto text-caption text-primary">
            {step.asked?.reason ?? 'This needs your approval'}.
            {step.asked?.level === 'always_ask' && autoRun ? ' Auto-run does not cover it.' : ''} Run it?
          </span>
          <Button size="sm" variant="secondary" className="bg-surface" onClick={() => onDecide(step.call.callId, false)}>
            Deny
          </Button>
          <Button size="sm" variant="primary" onClick={() => onDecide(step.call.callId, true)}>
            Approve
          </Button>
        </div>
      )}
      {step.result && changes && outcome === 'ok' && <DiffLines text={output} />}
      {step.result && !(changes && outcome === 'ok') && (
        <pre
          className={cx(
            'mt-1.5 max-h-64 overflow-auto font-mono text-caption2',
            // command output and the lines of a file are columns: scroll sideways rather than wrap them apart
            (command && !refused) || (verb === 'Read' && outcome === 'ok') ? 'whitespace-pre' : 'whitespace-pre-wrap break-words',
            refused ? 'text-primary' : 'text-secondary',
          )}
        >
          {outcome === 'denied'
            ? step.settled?.by === 'timeout'
              ? 'Not run: nobody answered the approval request in time.'
              : 'Not run: you denied it.'
            : outcome === 'blocked'
              ? output.replace(/^BLOCKED:\s*/, '')
              : output || '(no output)'}
        </pre>
      )}
    </div>
  )
}
