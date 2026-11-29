import type { ReactNode } from 'react'

/**
 * A small Markdown renderer for model answers: headings, lists, tables, fenced code, bold, inline
 * code and links. It builds React nodes and never sets HTML, so whatever a model writes stays
 * text. Anything it does not recognise is shown as written.
 */

/** A link in an answer leaves the app: it opens beside it, and only an address of the web is one. */
const LINK = /^\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)$/

function inline(text: string, keyPrefix: string): ReactNode[] {
  const nodes: ReactNode[] = []
  const pattern = /(`[^`\n]+`|\*\*[^*\n]+\*\*|\[[^\]\n]+\]\(https?:\/\/[^\s)]+\))/g
  let last = 0
  let match: RegExpExecArray | null
  while ((match = pattern.exec(text)) !== null) {
    if (match.index > last) nodes.push(text.slice(last, match.index))
    const token = match[0]
    const key = `${keyPrefix}-${match.index}`
    const link = LINK.exec(token)
    nodes.push(
      token.startsWith('`') ? (
        <code key={key} className="rounded-[4px] bg-surface-secondary px-1 py-0.5 font-mono text-[0.9em]">
          {token.slice(1, -1)}
        </code>
      ) : link ? (
        <a key={key} href={link[2]} target="_blank" rel="noreferrer noopener" className="text-accent underline-offset-2 hover:underline">
          {link[1]}
        </a>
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
/** The line under a table's header: |---|:--:|---| */
const RULE = /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$/
const ROW = /^\s*\|.*\|\s*$/

/** The cells of one row of a table. A | inside `code` is part of its cell. */
function cells(row: string): string[] {
  const inner = row.trim().replace(/^\|/, '').replace(/\|$/, '')
  const out: string[] = []
  let cell = ''
  let code = false
  for (let at = 0; at < inner.length; at += 1) {
    const char = inner[at]
    if (char === '`') code = !code
    if (char === '\\' && inner[at + 1] === '|') {
      cell += '|'
      at += 1
    } else if (char === '|' && !code) {
      out.push(cell.trim())
      cell = ''
    } else {
      cell += char
    }
  }
  out.push(cell.trim())
  return out
}

/** A table starts where a row is followed by the line that rules off its header. */
const startsTable = (lines: string[], at: number) => lines[at].includes('|') && at + 1 < lines.length && lines[at + 1].includes('-') && RULE.test(lines[at + 1])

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
        // as wide as its longest line, into the free space beside the text, before it scrolls
        <pre key={key} className="bleed overflow-x-auto rounded-md bg-surface-secondary px-3.5 py-3 font-mono text-code text-primary">
          {code.join('\n')}
        </pre>,
      )
      continue
    }

    const heading = HEADING.exec(line)
    if (heading) {
      blocks.push(
        <p key={key} role="heading" aria-level={heading[1].length + 1} className={heading[1].length <= 2 ? 'pt-1.5 text-body font-semibold text-primary' : 'pt-1 font-semibold text-primary'}>
          {inline(heading[2], key)}
        </p>,
      )
      i += 1
      continue
    }

    if (startsTable(lines, i)) {
      const head = cells(line)
      const rows: string[][] = []
      i += 2
      while (i < lines.length && (ROW.test(lines[i]) || (lines[i].includes('|') && lines[i].trim() !== ''))) rows.push(cells(lines[i++]))
      blocks.push(
        <div key={key} className="bleed overflow-x-auto">
          <table className="w-full border-collapse text-left text-sm">
            <thead>
              <tr>
                {head.map((cell, column) => (
                  <th key={column} scope="col" className="border-b border-stroke px-3 py-1.5 font-semibold text-primary first:pl-0">
                    {inline(cell, `${key}-h${column}`)}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {rows.map((row, at) => (
                <tr key={at}>
                  {head.map((_, column) => (
                    <td key={column} className="border-b border-stroke-light px-3 py-1.5 align-top first:pl-0">
                      {inline(row[column] ?? '', `${key}-r${at}c${column}`)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>,
      )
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
        <List key={key} className={ordered ? 'list-decimal space-y-1 pl-6 marker:text-secondary' : 'list-disc space-y-1 pl-6 marker:text-tertiary'}>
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
      !NUMBERED.test(lines[i]) &&
      !startsTable(lines, i)
    ) {
      paragraph.push(lines[i++])
    }
    blocks.push(
      <p key={key} className="whitespace-pre-wrap">
        {inline(paragraph.join('\n'), key)}
      </p>,
    )
  }

  return <div className="space-y-3 break-words">{blocks}</div>
}
