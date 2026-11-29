import { useEffect, useState } from 'react'
import { api } from '../../lib/api'
import type { RunImage } from '../../types/triage'
import { Icon } from '../ui/Icons'

interface Props {
  images: RunImage[]
  /** the message is on its way to the app, so where its pictures are saved is not known yet */
  sending?: boolean
}

/**
 * The pictures the person attached to a message, under it. Each one is captioned with what the
 * agent knows it by, because that is what the person and the agent call it by afterwards: where
 * the app saved it in the triage folder, or the name it was uploaded to Devin under. A click on
 * the caption copies it, a click on the picture opens it.
 */
export function Pictures({ images, sending = false }: Props) {
  return (
    <ul className="flex max-w-[85%] flex-wrap justify-end gap-2.5" aria-label="Pictures attached to this message">
      {/* a picture keeps its place when its path arrives, so it is known by its place */}
      {images.map((image, index) => (
        <Picture key={index} image={image} sending={sending} />
      ))}
    </ul>
  )
}

function Picture({ image, sending }: { image: RunImage; sending: boolean }) {
  const [copied, setCopied] = useState(false)
  // a file the person has since deleted from the triage folder
  const [gone, setGone] = useState(false)
  useEffect(() => {
    if (!copied) return
    const timer = window.setTimeout(() => setCopied(false), 1500)
    return () => window.clearTimeout(timer)
  }, [copied])

  const frame = 'block h-28 w-44 overflow-hidden rounded-md border border-stroke-light bg-surface-secondary'
  const picture = gone ? (
    <span className="flex h-full items-center justify-center gap-1.5 px-2 text-center text-caption text-tertiary">
      <Icon name="image" size={14} className="shrink-0" />
      No longer in the triage folder
    </span>
  ) : (
    <img src={image.src} alt={image.name} draggable={false} loading="lazy" onError={() => setGone(true)} className="h-full w-full object-cover" />
  )
  const path = image.path
  // what the agent knows the picture by: its path in the triage folder, or the name it went to Devin under
  const known = path ?? image.caption
  // a picture the app can serve again opens in a tab of its own; one that is only in this page cannot
  const full = path ? api.uploadUrl(path) : image.src.startsWith('data:') ? undefined : image.src
  return (
    <li className="w-44">
      {full && !gone ? (
        <a href={full} target="_blank" rel="noreferrer" title={`Open ${image.name}`} className={`${frame} transition-opacity hover:opacity-90`}>
          {picture}
        </a>
      ) : (
        <span className={frame}>{picture}</span>
      )}
      {known ? (
        <button
          type="button"
          onClick={() => {
            void navigator.clipboard?.writeText(known)
            setCopied(true)
          }}
          aria-label={path ? `Copy the path ${path}` : `Copy the name ${known}`}
          title={path ? 'Copy this path, to refer to the picture in a later message' : 'Copy this name, to refer to the picture in a later message'}
          className="mt-1 flex w-full items-start gap-1 text-left font-mono text-caption text-secondary hover:text-primary"
        >
          <span className="min-w-0 flex-1 break-all">{known}</span>
          <Icon name={copied ? 'check' : 'copy'} size={12} className={copied ? 'mt-0.5 shrink-0 text-healthy' : 'mt-0.5 shrink-0 text-tertiary'} />
        </button>
      ) : (
        <p className="mt-1 text-caption text-tertiary">{sending ? 'Saving…' : 'Not saved'}</p>
      )}
    </li>
  )
}
