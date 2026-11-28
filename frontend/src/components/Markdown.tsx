import type { ReactNode } from 'react'

/**
 * A small Markdown renderer for model answers: headings, lists, fenced code, bold and inline
 * code. It builds React nodes and never sets HTML, so whatever a model writes stays text.
 * Anything it does not recognise is shown as written.
 */

function inline(text: string, keyPrefix: string): ReactNode[] {
  const nodes: ReactNode[] = []
  const pattern = /(`[^`\n]+`|\*\*[^*\n]+\*\*)/g
  let last = 0
  let match: RegExpExecArray | null
  while ((match = pattern.exec(text)) !== null) {
    if (match.index > last) nodes.push(text.slice(last, match.index))
    const token = match[0]
    const key = `${keyPrefix}-${match.index}`
    nodes.push(
      token.startsWith('`') ? (
        <code key={key} className="rounded-[4px] bg-surface-secondary px-1 py-0.5 font-mono text-[0.92em]">
          {token.slice(1, -1)}
        </code>
      ) : (
        <strong key={key} className="font-semibold">
          {token.slice(2, -2)}
        </strong>
      ),
    )
    last = match.index + token.length
  }
  if (last < text.length) nodes.push(text.slice(last))
  return nodes
}

const BULLET = /^\s*[-*•]\s+(.*)$/
const NUMBERED = /^\s*\d+[.)]\s+(.*)$/
const HEADING = /^(#{1,4})\s+(.*)$/
const FENCE = /^\s*```/

export function Markdown({ text }: { text: string }) {
  const lines = text.split('\n')
  const blocks: ReactNode[] = []
  let i = 0

  while (i < lines.length) {
    const line = lines[i]
    const key = `b${i}`

    if (FENCE.test(line)) {
      const code: string[] = []
      i += 1
      // an unclosed fence (the answer is still streaming) runs to the end
      while (i < lines.length && !FENCE.test(lines[i])) code.push(lines[i++])
      i += 1
      blocks.push(
        <pre key={key} className="overflow-x-auto rounded-md bg-surface-secondary p-3 font-mono text-caption text-primary">
          {code.join('\n')}
        </pre>,
      )
      continue
    }

    const heading = HEADING.exec(line)
    if (heading) {
      blocks.push(
        <p key={key} className="font-semibold text-primary">
          {inline(heading[2], key)}
        </p>,
      )
      i += 1
      continue
    }

    if (BULLET.test(line) || NUMBERED.test(line)) {
      const ordered = NUMBERED.test(line)
      const matcher = ordered ? NUMBERED : BULLET
      const items: ReactNode[] = []
      while (i < lines.length && matcher.test(lines[i])) {
        items.push(<li key={`i${i}`}>{inline(matcher.exec(lines[i])![1], `i${i}`)}</li>)
        i += 1
      }
      const List = ordered ? 'ol' : 'ul'
      blocks.push(
        <List key={key} className={ordered ? 'list-decimal space-y-1 pl-5' : 'list-disc space-y-1 pl-5'}>
          {items}
        </List>,
      )
      continue
    }

    if (line.trim() === '') {
      i += 1
      continue
    }

    const paragraph: string[] = []
    while (
      i < lines.length &&
      lines[i].trim() !== '' &&
      !FENCE.test(lines[i]) &&
      !HEADING.test(lines[i]) &&
      !BULLET.test(lines[i]) &&
      !NUMBERED.test(lines[i])
    ) {
      paragraph.push(lines[i++])
    }
    blocks.push(
      <p key={key} className="whitespace-pre-wrap">
        {inline(paragraph.join('\n'), key)}
      </p>,
    )
  }

  return <div className="space-y-2.5 break-words">{blocks}</div>
}
