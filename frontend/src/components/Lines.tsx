import { useState, type ReactNode } from 'react'
import { cx } from '../lib/cx'

/** Output longer than this is folded. Nothing in a step scrolls up and down by itself: the page does. */
const FOLD_OVER = 24
/** What a folded output shows: where it starts and, for a command, how it ended. */
const HEAD_LINES = 12
const TAIL_LINES = 6
const FILE_LINES = 18

const count = (lines: number) => `${lines} ${lines === 1 ? 'line' : 'lines'}`

/** The line between the two ends of a folded output, and the one that folds it again. */
function FoldButton({ onClick, children }: { onClick: () => void; children: ReactNode }) {
  return (
    // it stays in view when the lines around it are scrolled sideways
    <div className="sticky left-0 flex w-full items-center gap-2 py-1 font-sans">
      <button
        type="button"
        onClick={onClick}
        className="rounded-full border border-stroke-light bg-surface px-2.5 py-0.5 text-caption font-medium text-secondary transition-colors hover:text-primary"
      >
        {children}
      </button>
      <span className="h-px flex-1 bg-stroke-light" />
    </div>
  )
}

/**
 * Lines of text as they were printed. A long run of them is folded to its start (and, for a
 * command, its end, which is where the error or the summary is) until it is asked for in full.
 * Long lines scroll sideways inside the step; nothing here scrolls up and down.
 *
 * @param columns the lines are columns that must not be wrapped apart: command output, a file
 * @param ends    what folding keeps: both ends of a command's output, or the start of a file
 * @param line    how one line is drawn, for a diff
 */
export function Lines({
  text,
  columns,
  ends,
  className,
  line,
}: {
  text: string
  columns: boolean
  ends: 'both' | 'start'
  className?: string
  line?: (text: string, index: number) => ReactNode
}) {
  const [all, setAll] = useState(false)
  const lines = text.replace(/\n+$/, '').split('\n')
  const folded = !all && lines.length > FOLD_OVER
  const head = folded ? lines.slice(0, ends === 'both' ? HEAD_LINES : FILE_LINES) : lines
  const tail = folded && ends === 'both' ? lines.slice(-TAIL_LINES) : []
  const hidden = lines.length - head.length - tail.length
  const draw = (part: string[], offset: number) =>
    line ? part.map((each, index) => line(each, offset + index)) : part.join('\n')
  // columns ask for the room their longest line needs; text that wraps asks for none
  const block = cx('font-mono text-code', columns ? 'w-max min-w-full whitespace-pre' : 'whitespace-pre-wrap break-words contain-inline-size', className)
  return (
    <div className={cx('mt-1.5', columns && 'overflow-x-auto')} data-lines={lines.length}>
      <pre className={block}>{draw(head, 0)}</pre>
      {folded && <FoldButton onClick={() => setAll(true)}>{ends === 'both' ? `Show ${count(hidden)} more` : `Show all ${count(lines.length)}`}</FoldButton>}
      {tail.length > 0 && <pre className={block}>{draw(tail, lines.length - tail.length)}</pre>}
      {all && lines.length > FOLD_OVER && <FoldButton onClick={() => setAll(false)}>Show less</FoldButton>}
    </div>
  )
}

/** Lines taken out in red and lines put in in green, the way a diff is read. */
export function DiffLines({ text }: { text: string }) {
  return (
    <Lines
      text={text}
      columns
      ends="start"
      className="text-secondary"
      line={(line, index) => (
        <span
          key={index}
          className={cx(
            'block min-w-max whitespace-pre rounded-[3px] px-1.5',
            line.startsWith('+ ') || line === '+' ? 'bg-healthy-tint text-primary' : '',
            line.startsWith('- ') || line === '-' ? 'bg-critical-tint text-primary' : '',
            line.startsWith('@@') || line.startsWith('…') ? 'text-tertiary' : '',
          )}
        >
          {line || ' '}
        </span>
      )}
    />
  )
}

/**
 * A change as git tells it: hunks whose lines start with a space, a plus or a minus. Put-in lines
 * are green and taken-out lines red, with the sign in a column of its own, the same as a change
 * an agent made in the chat.
 */
export function UnifiedDiff({ text }: { text: string }) {
  // whatever comes before the first hunk names the file, and is not a line of it
  const first = text.split('\n').findIndex((line) => line.startsWith('@@'))
  return (
    <Lines
      text={text}
      columns
      ends="start"
      className="text-secondary"
      line={(line, index) => {
        const quiet = index < first || line.startsWith('@@') || line.startsWith('\\')
        const sign = quiet ? '' : line.charAt(0)
        return (
          <span
            key={index}
            className={cx(
              'block min-w-max whitespace-pre rounded-[3px] px-1.5',
              sign === '+' && 'bg-healthy-tint text-primary',
              sign === '-' && 'bg-critical-tint text-primary',
              quiet && 'text-tertiary',
            )}
          >
            {quiet ? line : `${sign || ' '} ${line.slice(1)}`}
          </span>
        )
      }}
    />
  )
}
