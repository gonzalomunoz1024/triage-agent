import { useState, type ReactNode } from 'react'
import { cx } from '../../lib/cx'

/** A message longer than this is folded, so a pasted log does not push the answer off the page. */
const FOLD_CHARS = 1200
const FOLD_LINES = 14

interface Props {
  text: string
  /** what rode along with the message: skills, screenshots */
  below?: ReactNode
}

/** What the person said, on the right, the way a chat shows it. */
export function Bubble({ text, below }: Props) {
  const long = text.length > FOLD_CHARS || text.split('\n').length > FOLD_LINES
  const [all, setAll] = useState(false)
  return (
    <div className="flex flex-col items-end gap-1.5">
      <div className="max-w-[85%] rounded-xl rounded-br-sm bg-surface-secondary px-4 py-2.5 text-prose text-primary">
        <p className={cx('whitespace-pre-wrap break-words', long && !all && 'line-clamp-[12]')}>{text}</p>
        {long && (
          <button
            type="button"
            onClick={() => setAll(!all)}
            className="mt-1.5 text-caption font-medium text-secondary underline-offset-2 hover:text-primary hover:underline"
          >
            {all ? 'Show less' : 'Show all of it'}
          </button>
        )}
      </div>
      {below}
    </div>
  )
}
