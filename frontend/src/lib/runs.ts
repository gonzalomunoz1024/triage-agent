import type { Findings, PromptEvent, Run } from '../types/triage'

export type Of<T extends PromptEvent['type']> = Extract<PromptEvent, { type: T }>

export const isLive = (run: Run): boolean => run.state === 'sending' || run.state === 'streaming'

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

/** One thing that happened in a run, in the order it happened. */
export type Item =
  | { kind: 'text'; key: string; text: string }
  | { kind: 'step'; key: string; step: Step }
  | { kind: 'question'; key: string; question: Of<'question'>; answered?: Of<'answered'>; over: boolean }
  | { kind: 'findings'; key: string; findings: Findings }
  | { kind: 'nudge'; key: string; reason: Of<'nudged'>['reason'] }

/** The two tools that speak to the person. They are shown as a question and a report, not as tool calls. */
const SPOKEN_TOOLS = new Set(['ask_user', 'report_findings'])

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
      else items.push({ kind: 'text', key: `text-${index}`, text: event.text })
    } else if (event.type === 'tool_call') {
      if (!SPOKEN_TOOLS.has(event.name)) items.push({ kind: 'step', key: `step-${event.callId}`, step: { call: event, ...about.get(event.callId) } })
    } else if (event.type === 'question') {
      items.push({
        kind: 'question',
        key: `question-${event.callId}`,
        question: event,
        answered: answers.get(event.callId),
        over: !!about.get(event.callId)?.result,
      })
    } else if (event.type === 'findings') {
      items.push({ kind: 'findings', key: `findings-${event.callId}-${index}`, findings: event.findings })
    } else if (event.type === 'nudged') {
      items.push({ kind: 'nudge', key: `nudge-${index}`, reason: event.reason })
    }
  })
  return items.filter((item) => item.kind !== 'text' || item.text.trim().length > 0)
}

/** A report as Markdown, for pasting into a ticket or a pull request. */
export function findingsMarkdown(findings: Findings): string {
  const lines = [`**${findings.summary}**`, '', `Root cause: ${findings.rootCause}`]
  if (findings.locations.length > 0) {
    lines.push('', 'Where:')
    for (const place of findings.locations) {
      lines.push(`- \`${place.file}${place.line ? `:${place.line}` : ''}\`${place.note ? ` ${place.note}` : ''}`)
    }
  }
  if (findings.evidence.length > 0) {
    lines.push('', 'Evidence:')
    for (const quote of findings.evidence) lines.push('```', quote, '```')
  }
  if (findings.fix) lines.push('', `Fix: ${findings.fix}`)
  if (findings.notChecked.length > 0) {
    lines.push('', 'Not checked:')
    for (const open of findings.notChecked) lines.push(`- ${open}`)
  }
  lines.push('', `Confidence: ${findings.confidence} / 100`)
  return lines.join('\n')
}
