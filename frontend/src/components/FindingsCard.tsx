import type { ReactNode } from 'react'
import { cx } from '../lib/cx'
import { findingsMarkdown } from '../lib/runs'
import type { Findings } from '../types/triage'
import { CopyIconButton } from './CopyButton'
import { Icon } from './ui/Icons'

function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div>
      <h4 className="text-caption2 font-semibold uppercase tracking-wide text-tertiary">{label}</h4>
      <div className="mt-1.5 text-sm text-primary">{children}</div>
    </div>
  )
}

/** High is a cause the model saw; low is a lead to follow up. */
function tone(confidence: number): { bar: string; text: string; word: string } {
  if (confidence >= 80) return { bar: 'bg-healthy', text: 'text-healthy', word: 'High confidence' }
  if (confidence >= 50) return { bar: 'bg-accent', text: 'text-accent', word: 'Medium confidence' }
  return { bar: 'bg-warning', text: 'text-warning', word: 'Low confidence' }
}

/** The model's conclusion: what is wrong, why, where in the code, on what evidence, and how sure it is. */
export function FindingsCard({ findings }: { findings: Findings }) {
  const confidence = Math.max(0, Math.min(100, Math.round(findings.confidence) || 0))
  const { bar, text, word } = tone(confidence)
  // a report about a cluster alone has no file to point at, and one may come without evidence
  const locations = findings.locations ?? []
  const evidence = findings.evidence ?? []
  const notChecked = findings.notChecked ?? []
  return (
    <section aria-label="Findings" className="overflow-hidden rounded-lg border border-stroke-light bg-surface-tertiary">
      <header className="flex items-center gap-3 border-b border-stroke-light px-4 py-2.5">
        <Icon name="flag" size={15} className="shrink-0 text-accent" />
        <h3 className="text-footnote font-semibold text-primary">Findings</h3>
        <div className="ml-auto flex items-center gap-2.5">
          <span className={cx('hidden text-caption font-medium sm:inline', text)}>{word}</span>
          <div className="h-1.5 w-20 overflow-hidden rounded-full bg-surface-secondary" role="img" aria-label={`Confidence ${confidence} out of 100`}>
            <div className={cx('h-full rounded-full', bar)} style={{ width: `${confidence}%` }} />
          </div>
          <span className="text-caption tabular-nums text-secondary">{confidence}%</span>
          <CopyIconButton text={findingsMarkdown(findings)} label="Copy the report" />
        </div>
      </header>

      <div className="space-y-4 p-4">
        <p className="text-subheadline font-medium text-primary">{findings.summary}</p>

        {findings.rootCause && <Field label="Root cause">{findings.rootCause}</Field>}

        {locations.length > 0 && (
          <Field label="Where">
            <ul className="space-y-1.5">
              {locations.map((place, index) => (
                <li key={index} className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
                  <code className="break-all rounded-sm bg-surface-secondary px-1.5 py-0.5 font-mono text-caption text-primary">
                    {place.file}
                    {place.line ? <span className="text-accent">:{place.line}</span> : null}
                  </code>
                  {place.note && <span className="text-footnote text-secondary">{place.note}</span>}
                </li>
              ))}
            </ul>
          </Field>
        )}

        {evidence.length > 0 && (
          <Field label="Evidence">
            <div className="space-y-1.5">
              {evidence.map((quote, index) => (
                <pre key={index} className="max-h-40 overflow-auto whitespace-pre-wrap break-words rounded-sm border-l-2 border-stroke bg-surface-secondary px-3 py-2 font-mono text-caption2 text-secondary">
                  {quote}
                </pre>
              ))}
            </div>
          </Field>
        )}

        {findings.fix && <Field label="Fix">{findings.fix}</Field>}

        {notChecked.length > 0 && (
          <Field label="Not checked">
            <ul className="list-disc space-y-1 pl-5 text-footnote text-secondary">
              {notChecked.map((open, index) => (
                <li key={index}>{open}</li>
              ))}
            </ul>
          </Field>
        )}
      </div>
    </section>
  )
}
