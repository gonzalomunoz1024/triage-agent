import { useState } from 'react'
import type { Of } from '../lib/runs'
import { Button } from './ui/Button'
import { Icon } from './ui/Icons'

interface Props {
  question: Of<'question'>
  answered?: Of<'answered'>
  /** the model is still waiting for the answer */
  waiting: boolean
  onAnswer: (text: string) => void
}

/** Something the model needs from the person before it can go on: a choice, or a few words. */
export function QuestionCard({ question, answered, waiting, onAnswer }: Props) {
  const [text, setText] = useState('')
  // the answer is on its way: one answer is all a question takes
  const [sent, setSent] = useState(false)
  const open = waiting && !sent

  const give = (answer: string) => {
    const said = answer.trim()
    if (!open || !said) return
    setSent(true)
    onAnswer(said)
  }

  return (
    <section aria-label="Question for you" className="rounded-lg border border-accent/30 bg-accent-tint p-4">
      <div className="flex items-start gap-2.5">
        <Icon name="question" size={16} className="mt-0.5 shrink-0 text-accent" />
        <div className="min-w-0 flex-1">
          <p className="text-prose font-medium text-primary">{question.question}</p>
          {question.why && <p className="mt-1 text-footnote text-secondary">{question.why}</p>}

          {waiting ? (
            <>
              {question.options.length > 0 && (
                <div className="mt-3 flex flex-wrap gap-2">
                  {question.options.map((option) => (
                    <Button key={option} variant="capsule" size="sm" className="border-stroke bg-surface text-primary" disabled={!open} onClick={() => give(option)}>
                      {option}
                    </Button>
                  ))}
                </div>
              )}
              <form
                className="mt-3 flex gap-2"
                onSubmit={(e) => {
                  e.preventDefault()
                  give(text)
                }}
              >
                <input
                  value={text}
                  onChange={(e) => setText(e.target.value)}
                  disabled={!open}
                  aria-label="Your answer"
                  placeholder={question.options.length > 0 ? 'Or answer in your own words' : 'Your answer'}
                  className="no-focus-ring min-w-0 flex-1 rounded-md border border-stroke-light bg-surface px-3 py-1.5 text-sm text-primary outline-none placeholder:text-tertiary focus:border-accent"
                />
                <Button type="submit" variant="primary" size="sm" disabled={!open || !text.trim()}>
                  {sent ? 'Sent' : 'Answer'}
                </Button>
              </form>
            </>
          ) : answered?.answer ? (
            <p className="mt-2 text-footnote text-secondary">
              You answered: <span className="font-medium text-primary">{answered.answer}</span>
            </p>
          ) : (
            <p className="mt-2 text-footnote text-secondary">
              {answered?.by === 'timeout'
                ? 'Nobody answered in time, so the model went on with an assumption.'
                : 'This was not answered.'}
            </p>
          )}
        </div>
      </div>
    </section>
  )
}
