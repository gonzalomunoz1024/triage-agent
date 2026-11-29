import type { Findings, Plan, PromptEvent, Run } from '../types/triage'

export type Of<T extends PromptEvent['type']> = Extract<PromptEvent, { type: T }>

export const isLive = (run: Run): boolean => run.state === 'sending' || run.state === 'streaming'

/**
 * An event with every list and object the page reads in place. The server leaves out what is
 * empty, and a report with no file to point at, such as one about a cluster alone, once arrived
 * without its lists: reading one of them took the whole page down.
 */
export function whole(event: PromptEvent): PromptEvent {
  switch (event.type) {
    case 'chunk':
      return typeof event.text === 'string' ? event : { ...event, text: '' }
    case 'tool_call':
      return event.input && typeof event.input === 'object' ? event : { ...event, input: {} }
    case 'tool_result':
      return typeof event.output === 'string' ? event : { ...event, output: '' }
    case 'question':
      return Array.isArray(event.options) ? event : { ...event, options: [] }
    case 'findings': {
      const given: Partial<Findings> = event.findings ?? {}
      return {
        ...event,
        findings: {
          ...given,
          summary: given.summary ?? '',
          rootCause: given.rootCause ?? '',
          locations: Array.isArray(given.locations) ? given.locations : [],
          evidence: Array.isArray(given.evidence) ? given.evidence : [],
          confidence: Number.isFinite(given.confidence) ? (given.confidence as number) : 0,
          notChecked: Array.isArray(given.notChecked) ? given.notChecked : [],
        },
      }
    }
    case 'plan':
      return Array.isArray(event.plan?.steps) ? event : { ...event, plan: { steps: [] } }
    default:
      return event
  }
}

export function find<T extends PromptEvent['type']>(run: Run, type: T): Of<T> | undefined {
  return run.events.find((event): event is Of<T> => event.type === type)
}

export const answerText = (run: Run): string =>
  run.events.map((event) => (event.type === 'chunk' ? event.text : '')).join('')

/** Call ids of the tool calls in this run that are waiting for the person's approval right now. */
export function pendingApprovals(run: Run): string[] {
  if (!isLive(run)) return []
  const settled = new Set<string>()
  for (const event of run.events) {
    if (event.type === 'approval_resolved' || event.type === 'tool_result') settled.add(event.callId)
  }
  return run.events.flatMap((event) => (event.type === 'approval_requested' && !settled.has(event.callId) ? [event.callId] : []))
}

/** Call ids of the questions the model asked in this run that the person has not answered yet. */
export function pendingQuestions(run: Run): string[] {
  if (!isLive(run)) return []
  const settled = new Set<string>()
  for (const event of run.events) {
    if (event.type === 'answered' || event.type === 'tool_result') settled.add(event.callId)
  }
  return run.events.flatMap((event) => (event.type === 'question' && !settled.has(event.callId) ? [event.callId] : []))
}

/** How many things in this run wait for the person: approvals and questions. */
export const waitingOnPerson = (run: Run): number => pendingApprovals(run).length + pendingQuestions(run).length

export interface Step {
  call: Of<'tool_call'>
  result?: Of<'tool_result'>
  /** the app asked the person whether this call may run */
  asked?: Of<'approval_requested'>
  /** how that question, or auto-run, was settled */
  settled?: Of<'approval_resolved'>
}

/** One thing that happened in a run, in the order it happened. `at` is where its first event sits in the run. */
export type Item =
  | { kind: 'text'; key: string; at: number; text: string }
  | { kind: 'step'; key: string; at: number; step: Step }
  | { kind: 'question'; key: string; at: number; question: Of<'question'>; answered?: Of<'answered'>; over: boolean }
  | { kind: 'findings'; key: string; at: number; findings: Findings }
  /** the model's plan, where it first showed it, as it stands now */
  | { kind: 'plan'; key: string; at: number; plan: Plan }
  | { kind: 'nudge'; key: string; at: number; reason: Of<'nudged'>['reason'] }

/** The tools that speak to the person. They are shown as a plan, a question and a report, not as tool calls. */
const SPOKEN_TOOLS = new Set(['ask_user', 'report_findings', 'update_plan'])

/**
 * A run as the person reads it: what the model wrote, each tool call with what happened to it,
 * its questions and its report, in the order they came.
 */
export function timeline(run: Run): Item[] {
  const about = new Map<string, Omit<Step, 'call'>>()
  const entry = (callId: string) => {
    let found = about.get(callId)
    if (!found) about.set(callId, (found = {}))
    return found
  }
  const answers = new Map<string, Of<'answered'>>()
  for (const event of run.events) {
    if (event.type === 'tool_result') entry(event.callId).result = event
    else if (event.type === 'approval_requested') entry(event.callId).asked = event
    else if (event.type === 'approval_resolved') entry(event.callId).settled = event
    else if (event.type === 'answered') answers.set(event.callId, event)
  }

  const items: Item[] = []
  run.events.forEach((event, index) => {
    if (event.type === 'chunk') {
      const last = items[items.length - 1]
      if (last?.kind === 'text') last.text += event.text
      else items.push({ kind: 'text', key: `text-${index}`, at: index, text: event.text })
    } else if (event.type === 'tool_call') {
      if (!SPOKEN_TOOLS.has(event.name)) items.push({ kind: 'step', key: `step-${event.callId}`, at: index, step: { call: event, ...about.get(event.callId) } })
    } else if (event.type === 'question') {
      items.push({
        kind: 'question',
        key: `question-${event.callId}`,
        at: index,
        question: event,
        answered: answers.get(event.callId),
        over: !!about.get(event.callId)?.result,
      })
    } else if (event.type === 'findings') {
      items.push({ kind: 'findings', key: `findings-${event.callId}-${index}`, at: index, findings: event.findings })
    } else if (event.type === 'plan') {
      // one checklist for the whole answer: it stays where it was first shown and ticks in place
      const shown = items.find((item) => item.kind === 'plan')
      if (shown?.kind === 'plan') shown.plan = event.plan
      else items.push({ kind: 'plan', key: 'plan', at: index, plan: event.plan })
    } else if (event.type === 'nudged') {
      items.push({ kind: 'nudge', key: `nudge-${index}`, at: index, reason: event.reason })
    }
  })
  return items.filter((item) => item.kind !== 'text' || item.text.trim().length > 0)
}

type Of_<K extends Item['kind']> = Extract<Item, { kind: K }>

/** A stretch of a run as the chat shows it: something said, or the work between two things said. */
export type Block =
  | Of_<'text'>
  | Of_<'question'>
  | Of_<'findings'>
  | Of_<'plan'>
  | {
      kind: 'work'
      key: string
      /** the tool calls, and the pushes from the app, in order */
      items: Array<Of_<'step'> | Of_<'nudge'>>
      /** how long it took, once it is over and the page saw it happen */
      ms?: number
      /** a call in it waits for the person, or was refused: it is shown open */
      attention: boolean
      /** a call in it waits for the person right now: it cannot be folded away */
      waiting: boolean
      /** nothing came after it yet */
      last: boolean
    }

/**
 * A run as a chat: the model's words stay as they are, and the tool calls between them fold into
 * one line each ("Worked for 6 s"), the way a person would tell it.
 */
export function blocks(run: Run): Block[] {
  const items = timeline(run)
  const live = isLive(run)
  const out: Block[] = []
  items.forEach((item, index) => {
    if (item.kind !== 'step' && item.kind !== 'nudge') {
      out.push(item)
      return
    }
    const open = out[out.length - 1]
    if (open?.kind === 'work') {
      open.items.push(item)
    } else {
      out.push({ kind: 'work', key: `work-${item.key}`, items: [item], attention: false, waiting: false, last: false })
    }
    const group = out[out.length - 1]
    if (group.kind !== 'work') return
    const next = items[index + 1]
    if (next && (next.kind === 'step' || next.kind === 'nudge')) return
    // the group is complete: from the event before its first call to the event before whatever follows it
    const first = group.items[0].at
    const end = next ? next.at - 1 : run.events.length - 1
    const from = first > 0 ? run.times[first - 1] : run.startedAt
    const to = run.times[end]
    group.last = !next
    if ((next || !live) && from !== undefined && to !== undefined) group.ms = Math.max(0, to - from)
    group.waiting = group.items.some((entry) => {
      if (entry.kind !== 'step') return false
      const { asked, settled, result } = entry.step
      return live && !!asked && !settled && !result
    })
    group.attention =
      group.waiting ||
      group.items.some((entry) => {
        const outcome = entry.kind === 'step' ? entry.step.result?.outcome : undefined
        return outcome === 'blocked' || outcome === 'denied' || outcome === 'failed'
      })
  })
  return out
}

/** "6 s", "5 min 3 s", "1 h 4 min": how long something took, as a person says it. */
export function took(ms: number): string {
  const seconds = Math.round(ms / 1000)
  if (seconds < 60) return `${Math.max(seconds, 1)} s`
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) return seconds % 60 === 0 ? `${minutes} min` : `${minutes} min ${seconds % 60} s`
  return minutes % 60 === 0 ? `${Math.floor(minutes / 60)} h` : `${Math.floor(minutes / 60)} h ${minutes % 60} min`
}

/** A report as Markdown, for pasting into a ticket or a pull request. */
export function findingsMarkdown(findings: Findings): string {
  const lines = [`**${findings.summary}**`]
  if (findings.rootCause) lines.push('', `Root cause: ${findings.rootCause}`)
  const locations = findings.locations ?? []
  if (locations.length > 0) {
    lines.push('', 'Where:')
    for (const place of locations) {
      lines.push(`- \`${place.file}${place.line ? `:${place.line}` : ''}\`${place.note ? ` ${place.note}` : ''}`)
    }
  }
  const evidence = findings.evidence ?? []
  if (evidence.length > 0) {
    lines.push('', 'Evidence:')
    for (const quote of evidence) lines.push('```', quote, '```')
  }
  if (findings.fix) lines.push('', `Fix: ${findings.fix}`)
  const notChecked = findings.notChecked ?? []
  if (notChecked.length > 0) {
    lines.push('', 'Not checked:')
    for (const open of notChecked) lines.push(`- ${open}`)
  }
  lines.push('', `Confidence: ${findings.confidence} / 100`)
  return lines.join('\n')
}
